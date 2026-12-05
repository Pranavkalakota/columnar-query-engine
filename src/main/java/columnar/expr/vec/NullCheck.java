package columnar.expr.vec;

import columnar.vector.ColumnVector;
import columnar.vector.VectorBatch;

/** IS [NOT] NULL, read off the validity bitmap. */
record NullCheck(int index, boolean wantNull) implements BatchPredicate {

    @Override
    public int selectAll(VectorBatch batch, int n, int[] out) {
        ColumnVector column = batch.column(index);
        int k = 0;
        if (!column.mayHaveNulls()) {
            if (!wantNull) {
                for (int i = 0; i < n; i++) {
                    out[k++] = i;
                }
            }
            return k;
        }
        for (int i = 0; i < n; i++) {
            if (column.isNull(i) == wantNull) {
                out[k++] = i;
            }
        }
        return k;
    }

    @Override
    public int selectFrom(VectorBatch batch, int[] sel, int n, int[] out) {
        ColumnVector column = batch.column(index);
        int k = 0;
        if (!column.mayHaveNulls()) {
            if (!wantNull) {
                for (int i = 0; i < n; i++) {
                    out[k++] = sel[i];
                }
            }
            return k;
        }
        for (int i = 0; i < n; i++) {
            int r = sel[i];
            if (column.isNull(r) == wantNull) {
                out[k++] = r;
            }
        }
        return k;
    }
}
