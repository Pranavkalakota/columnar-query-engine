package columnar.expr.vec;

import columnar.expr.Expr;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;

/** Splits a batch's rows among a CASE's branches. */
final class CaseSplit {

    private final List<List<BatchPredicate>> conditions = new ArrayList<>();
    /** Per branch: matched rows, their positions, and how many. */
    int[][] rows;
    int[][] positions;
    final int[] counts;
    private int[] restRows = new int[0];
    private int[] restPositions = new int[0];

    CaseSplit(Expr.Case c, Schema schema) {
        for (Expr.When when : c.whens()) {
            conditions.add(PredicateCompiler.compile(when.condition(), schema));
        }
        int branches = conditions.size() + 1;
        rows = new int[branches][0];
        positions = new int[branches][0];
        counts = new int[branches];
    }

    /** Each WHEN claims its rows from those still unclaimed. */
    void split(VectorBatch batch, int[] sel, int n) {
        if (restRows.length < n) {
            restRows = new int[n];
            restPositions = new int[n];
            for (int b = 0; b < rows.length; b++) {
                rows[b] = new int[n];
                positions[b] = new int[n];
            }
        }
        for (int i = 0; i < n; i++) {
            restRows[i] = sel == null ? i : sel[i];
            restPositions[i] = i;
        }
        int rest = n;
        for (int b = 0; b < conditions.size(); b++) {
            int[] matched = rows[b];
            List<BatchPredicate> chain = conditions.get(b);
            int m = rest == 0 ? 0 : chain.get(0).selectFrom(batch, restRows, rest, matched);
            for (int c = 1; c < chain.size() && m > 0; c++) {
                m = chain.get(c).selectFrom(batch, matched, m, matched);
            }
            int k = 0;
            int kept = 0;
            for (int j = 0; j < rest; j++) {
                if (k < m && matched[k] == restRows[j]) {
                    positions[b][k++] = restPositions[j];
                } else {
                    restRows[kept] = restRows[j];
                    restPositions[kept++] = restPositions[j];
                }
            }
            counts[b] = m;
            rest = kept;
        }
        int last = conditions.size();
        System.arraycopy(restRows, 0, rows[last], 0, rest);
        System.arraycopy(restPositions, 0, positions[last], 0, rest);
        counts[last] = rest;
    }
}
