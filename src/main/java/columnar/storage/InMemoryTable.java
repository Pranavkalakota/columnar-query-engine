package columnar.storage;

import columnar.storage.csv.DelimitedLoader;
import columnar.storage.csv.DelimitedOptions;
import columnar.types.Schema;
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
    private final int batchSize;

    private InMemoryTable(Schema schema, List<VectorBatch> batches, long rowCount) {
        this.schema = schema;
        this.batches = Collections.unmodifiableList(batches);
        this.rowCount = rowCount;
        this.batchSize = uniformSize(batches);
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

    /** Total rows across every batch. */
    public long rowCount() {
        return rowCount;
    }

    /** One size for every batch, the last may be short. */
    private static int uniformSize(List<VectorBatch> batches) {
        if (batches.isEmpty()) {
            return 0;
        }
        int size = batches.get(0).capacity();
        for (int i = 0; i < batches.size(); i++) {
            VectorBatch batch = batches.get(i);
            boolean last = i == batches.size() - 1;
            if (batch.capacity() != size || (last ? batch.rowCount() > size : batch.rowCount() != size)) {
                return 0;
            }
        }
        return size;
    }

    /** Rows per batch, or 0 when batches are uneven. */
    public int batchSize() {
        return batchSize;
    }

    /** The same rows cut into batches of another size, copied. */
    public InMemoryTable withBatchSize(int size) {
        if (size < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + size);
        }
        return size == batchSize ? this : Rechunk.into(this, size);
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
