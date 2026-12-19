package columnar.exec.vec;

import columnar.exec.sort.SortKey;
import columnar.types.Ordering;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.List;

/** Compares rows of two batches by sort keys, like BufferOrder. */
public final class BatchOrder {

    private final int[] columns;
    private final List<SortKey> keys;

    public BatchOrder(Schema schema, List<SortKey> keys) {
        this.keys = List.copyOf(keys);
        this.columns = keys.stream().mapToInt(k -> schema.requireIndexOf(k.column())).toArray();
    }

    /** Physical rows i of a and j of b. */
    public int compare(VectorBatch a, int i, VectorBatch b, int j) {
        for (int k = 0; k < columns.length; k++) {
            ColumnVector x = a.column(columns[k]);
            ColumnVector y = b.column(columns[k]);
            boolean xNull = x.isNull(i);
            boolean yNull = y.isNull(j);
            if (xNull && yNull) {
                continue;
            }
            if (xNull || yNull) {
                return xNull == keys.get(k).nullsFirst() ? -1 : 1;
            }
            int c = values(x, i, y, j);
            if (c != 0) {
                return keys.get(k).descending() ? -c : c;
            }
        }
        return 0;
    }

    private static int values(ColumnVector a, int i, ColumnVector b, int j) {
        return switch (a) {
            case IntVector x -> Integer.compare(x.get(i), ((IntVector) b).get(j));
            case LongVector x -> Long.compare(x.get(i), ((LongVector) b).get(j));
            case DoubleVector x -> Ordering.compareDoubles(x.get(i), ((DoubleVector) b).get(j));
            case BooleanVector x -> Boolean.compare(x.get(i), ((BooleanVector) b).get(j));
            case StringVector x -> {
                StringVector y = (StringVector) b;
                yield Ordering.compareUtf8(x.data(), x.offsets()[i], x.offsets()[i + 1],
                        y.data(), y.offsets()[j], y.offsets()[j + 1]);
            }
            default -> throw new IllegalArgumentException("no order for " + a.type());
        };
    }
}
