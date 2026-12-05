package columnar.storage.colfile;

import columnar.types.Ordering;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;

/** A chunk's zone map; min and max skip NULLs, NaN. */
public record ChunkStats(int nullCount, boolean hasNaN, Object min, Object max) {

    /** Stats over rows 0..rows-1 of a vector. */
    static ChunkStats of(ColumnVector v, int rows) {
        int nulls = 0;
        if (v.mayHaveNulls()) {
            for (int i = 0; i < rows; i++) {
                if (v.isNull(i)) {
                    nulls++;
                }
            }
        }
        int lo = -1;
        int hi = -1;
        boolean nan = false;
        for (int i = 0; i < rows; i++) {
            if (v.isNull(i)) {
                continue;
            }
            if (v instanceof DoubleVector d && Double.isNaN(d.get(i))) {
                nan = true;
                continue;
            }
            if (lo < 0) {
                lo = i;
                hi = i;
            } else if (compare(v, i, lo) < 0) {
                lo = i;
            } else if (compare(v, i, hi) > 0) {
                hi = i;
            }
        }
        return lo < 0 ? new ChunkStats(nulls, nan, null, null)
                : new ChunkStats(nulls, nan, value(v, lo), value(v, hi));
    }

    /** DATE stays an Integer of epoch days, as stored. */
    private static Object value(ColumnVector v, int i) {
        return v instanceof IntVector x ? Integer.valueOf(x.get(i)) : v.valueAt(i);
    }

    private static int compare(ColumnVector v, int a, int b) {
        return switch (v) {
            case IntVector x -> Integer.compare(x.get(a), x.get(b));
            case LongVector x -> Long.compare(x.get(a), x.get(b));
            case DoubleVector x -> Ordering.compareDoubles(x.get(a), x.get(b));
            case BooleanVector x -> Boolean.compare(x.get(a), x.get(b));
            case StringVector x -> Ordering.compareUtf8(x.data(), x.offsets()[a], x.offsets()[a + 1],
                    x.data(), x.offsets()[b], x.offsets()[b + 1]);
            default -> throw new IllegalArgumentException("no ordering for " + v.type());
        };
    }
}
