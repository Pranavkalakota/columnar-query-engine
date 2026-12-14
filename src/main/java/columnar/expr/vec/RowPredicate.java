package columnar.expr.vec;

import columnar.exec.row.BatchRow;
import columnar.expr.Expr;
import columnar.expr.RowEvaluator;
import columnar.types.Schema;
import columnar.vector.VectorBatch;

/** A predicate with no kernel, evaluated one row at a time. */
final class RowPredicate implements BatchPredicate {

    private final RowEvaluator evaluator;
    private BatchRow row;

    RowPredicate(Expr predicate, Schema schema) {
        this.evaluator = new RowEvaluator(predicate, schema);
    }

    @Override
    public int selectAll(VectorBatch batch, int n, int[] out) {
        point(batch);
        int kept = 0;
        for (int r = 0; r < n; r++) {
            kept = keep(r, out, kept);
        }
        return kept;
    }

    @Override
    public int selectFrom(VectorBatch batch, int[] sel, int n, int[] out) {
        point(batch);
        int kept = 0;
        for (int i = 0; i < n; i++) {
            kept = keep(sel[i], out, kept);
        }
        return kept;
    }

    private void point(VectorBatch batch) {
        if (row == null) {
            row = new BatchRow(batch);
        } else {
            row.reset(batch);
        }
    }

    /** Only TRUE keeps a row; NULL drops it, as WHERE does. */
    private int keep(int r, int[] out, int kept) {
        row.position(r);
        if (Boolean.TRUE.equals(evaluator.evaluate(row))) {
            out[kept++] = r;
        }
        return kept;
    }
}
