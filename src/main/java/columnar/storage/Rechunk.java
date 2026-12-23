package columnar.storage;

import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;

/** Copies a table's rows into batches of a new size. */
public final class Rechunk {

    private Rechunk() {
    }

    /** Physical rows in order; any leftover selection is ignored. */
    static InMemoryTable into(InMemoryTable table, int size) {
        Schema schema = table.schema();
        List<VectorBatch> out = new ArrayList<>();
        VectorBatch current = null;
        int filled = 0;
        for (VectorBatch source : table.batches()) {
            int from = 0;
            while (from < source.rowCount()) {
                if (current == null) {
                    current = VectorBatch.allocate(schema, size);
                    filled = 0;
                }
                int n = Math.min(size - filled, source.rowCount() - from);
                for (int c = 0; c < schema.size(); c++) {
                    copy(source.column(c), from, current.column(c), filled, n);
                }
                from += n;
                filled += n;
                if (filled == size) {
                    current.setRowCount(filled);
                    out.add(current);
                    current = null;
                }
            }
        }
        if (current != null) {
            current.setRowCount(filled);
            out.add(current);
        }
        return InMemoryTable.of(schema, out);
    }

    /** Copies n rows; string targets append, ignoring to. */
    public static void copy(ColumnVector src, int from, ColumnVector dst, int to, int n) {
        switch (src.type()) {
            case INT32, DATE -> System.arraycopy(((IntVector) src).values(), from,
                    ((IntVector) dst).values(), to, n);
            case INT64, DECIMAL -> System.arraycopy(((LongVector) src).values(), from,
                    ((LongVector) dst).values(), to, n);
            case DOUBLE -> System.arraycopy(((DoubleVector) src).values(), from,
                    ((DoubleVector) dst).values(), to, n);
            case BOOLEAN -> {
                for (int i = 0; i < n; i++) {
                    ((BooleanVector) dst).set(to + i, ((BooleanVector) src).get(from + i));
                }
            }
            case VARCHAR -> {
                copyStrings((StringVector) src, from, (StringVector) dst, n);
                return;
            }
        }
        if (src.mayHaveNulls()) {
            for (int i = 0; i < n; i++) {
                if (src.isNull(from + i)) {
                    dst.setNull(to + i);
                }
            }
        }
    }

    /** Strings append in order, so NULLs go in as NULLs. */
    private static void copyStrings(StringVector src, int from, StringVector dst, int n) {
        byte[] data = src.data();
        int[] offsets = src.offsets();
        for (int i = from; i < from + n; i++) {
            if (src.isNull(i)) {
                dst.appendNull();
            } else {
                dst.append(data, offsets[i], offsets[i + 1] - offsets[i]);
            }
        }
    }
}
