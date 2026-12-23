package columnar.expr.vec;

import columnar.expr.BinaryOp;
import columnar.vector.LongVector;
import columnar.vector.Validity;
import columnar.vector.VectorBatch;

/** Long column within [lo, hi]; NOT EQUAL means outside. */
final class LongRange implements BatchPredicate {

    private final int index;
    private final long lo;
    private final long width;
    private final boolean outside;
    private final boolean none;

    private LongRange(int index, long lo, long hi, boolean outside, boolean none) {
        this.index = index;
        this.lo = lo;
        this.width = hi - lo;
        this.outside = outside;
        this.none = none;
    }

    static LongRange of(int index, BinaryOp op, long c) {
        return switch (op) {
            case LESS -> new LongRange(index, Long.MIN_VALUE, c - 1, false, c == Long.MIN_VALUE);
            case LESS_OR_EQUAL -> new LongRange(index, Long.MIN_VALUE, c, false, false);
            case GREATER -> new LongRange(index, c + 1, Long.MAX_VALUE, false, c == Long.MAX_VALUE);
            case GREATER_OR_EQUAL -> new LongRange(index, c, Long.MAX_VALUE, false, false);
            case EQUAL -> new LongRange(index, c, c, false, false);
            case NOT_EQUAL -> new LongRange(index, c, c, true, false);
            default -> throw new UnsupportedOperationException("not a comparison: " + op);
        };
    }

    /** One unsigned compare tests both bounds. */
    private boolean passes(long v) {
        return Long.compareUnsigned(v - lo, width) <= 0 != outside;
    }

    @Override
    public int selectAll(VectorBatch batch, int n, int[] out) {
        LongVector column = (LongVector) batch.column(index);
        long[] v = column.values();
        Validity nulls = column.validity();
        if (Simd.ON && !none) {
            return SimdCompare.longRange(v, lo, width, outside, nulls, n, out);
        }
        boolean check = nulls.mayHaveNulls();
        int k = 0;
        for (int i = 0; i < n && !none; i++) {
            if (passes(v[i]) && (!check || nulls.isValid(i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    @Override
    public int selectFrom(VectorBatch batch, int[] sel, int n, int[] out) {
        LongVector column = (LongVector) batch.column(index);
        long[] v = column.values();
        Validity nulls = column.validity();
        boolean check = nulls.mayHaveNulls();
        int k = 0;
        for (int i = 0; i < n && !none; i++) {
            int r = sel[i];
            if (passes(v[r]) && (!check || nulls.isValid(r))) {
                out[k++] = r;
            }
        }
        return k;
    }
}
