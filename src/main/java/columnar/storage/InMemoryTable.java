package columnar.storage;

import columnar.storage.csv.DelimitedLoader;
import columnar.storage.csv.DelimitedOptions;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A table held in memory as batches. */
public final class InMemoryTable {

    private final Schema schema;
    private final List<VectorBatch> batches;
    private final long rowCount;

    private InMemoryTable(Schema schema, List<VectorBatch> batches, long rowCount) {
        this.schema = schema;
        this.batches = Collections.unmodifiableList(batches);
        this.rowCount = rowCount;
    }

    /** Builds a table from existing batches. */
    public static InMemoryTable of(Schema schema, List<VectorBatch> batches) {
        long rows = 0;
        for (VectorBatch batch : batches) {
            rows += batch.rowCount();
        }
        return new InMemoryTable(schema, new ArrayList<>(batches), rows);
    }

    /** Reads a delimited file fully into memory. */
    public static InMemoryTable load(Path file, Schema schema, DelimitedOptions options, int batchSize)
            throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return load(in, schema, options, batchSize);
        }
    }

    public static InMemoryTable load(InputStream in, Schema schema, DelimitedOptions options, int batchSize)
            throws IOException {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        List<VectorBatch> batches = new ArrayList<>();
        long rows = 0;
        try (DelimitedLoader loader = new DelimitedLoader(in, schema, options)) {
            while (true) {
                VectorBatch batch = VectorBatch.allocate(schema, batchSize);
                if (!loader.loadInto(batch)) {
                    break;
                }
                rows += batch.rowCount();
                batches.add(batch);
            }
        }
        return new InMemoryTable(schema, batches, rows);
    }

    public Schema schema() {
        return schema;
    }

    public boolean isBatchedAt(int batchSize) {
        for (int i = 0; i < batches.size(); i++) {
            int rows = batches.get(i).rowCount();
            boolean last = i == batches.size() - 1;
            if (last ? rows < 1 || rows > batchSize : rows != batchSize) {
                return false;
            }
        }
        return true;
    }

    public InMemoryTable rebatch(int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        if (isBatchedAt(batchSize)) {
            return this;
        }
        List<VectorBatch> out = new ArrayList<>();
        VectorBatch target = null;
        for (VectorBatch source : batches) {
            int from = 0;
            int rows = source.rowCount();
            while (from < rows) {
                if (target == null || target.rowCount() == batchSize) {
                    target = VectorBatch.allocate(schema, batchSize);
                    out.add(target);
                }
                int n = Math.min(rows - from, batchSize - target.rowCount());
                int at = target.rowCount();
                for (int c = 0; c < schema.size(); c++) {
                    copy(source.column(c), from, target.column(c), at, n);
                }
                target.setRowCount(at + n);
                from += n;
            }
        }
        return new InMemoryTable(schema, out, rowCount);
    }

    private static void copy(ColumnVector src, int from, ColumnVector dst, int at, int n) {
        switch (src) {
            case IntVector s -> System.arraycopy(s.values(), from, ((IntVector) dst).values(), at, n);
            case LongVector s -> System.arraycopy(s.values(), from, ((LongVector) dst).values(), at, n);
            case DoubleVector s -> System.arraycopy(s.values(), from, ((DoubleVector) dst).values(), at, n);
            case BooleanVector s -> {
                BooleanVector d = (BooleanVector) dst;
                for (int r = 0; r < n; r++) {
                    d.set(at + r, s.get(from + r));
                }
            }
            case StringVector s -> {
                StringVector d = (StringVector) dst;
                byte[] data = s.data();
                int[] offsets = s.offsets();
                for (int r = from; r < from + n; r++) {
                    if (s.isNull(r)) {
                        d.appendNull();
                    } else {
                        d.append(data, offsets[r], offsets[r + 1] - offsets[r]);
                    }
                }
                return;
            }
            default -> throw new UnsupportedOperationException("cannot copy " + src.getClass().getSimpleName());
        }
        if (src.mayHaveNulls()) {
            for (int r = 0; r < n; r++) {
                if (src.isNull(from + r)) {
                    dst.setNull(at + r);
                }
            }
        }
    }

    /** Total rows across every batch. */
    public long rowCount() {
        return rowCount;
    }

    public int batchCount() {
        return batches.size();
    }

    public VectorBatch batch(int index) {
        return batches.get(index);
    }

    /** The batches, in order. */
    public List<VectorBatch> batches() {
        return batches;
    }
}
