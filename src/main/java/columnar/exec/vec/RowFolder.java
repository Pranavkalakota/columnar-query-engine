package columnar.exec.vec;

import columnar.exec.agg.Accumulator;
import columnar.exec.agg.Aggregate;
import columnar.exec.row.BatchRow;
import columnar.expr.RowEvaluator;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;

/** An aggregate with no kernel, folded with the row engine's accumulators. */
final class RowFolder extends GroupFolder {

    private final Aggregate aggregate;
    private final Schema input;
    private final RowEvaluator evaluator;
    private final List<Accumulator> groups = new ArrayList<>();
    private BatchRow row;

    RowFolder(Aggregate aggregate, Schema input) {
        this.aggregate = aggregate;
        this.input = input;
        this.evaluator = new RowEvaluator(aggregate.input(), input);
    }

    @Override
    void ensure(int count) {
        while (groups.size() < count) {
            groups.add(Accumulator.create(aggregate.function(), aggregate.resultType(input)));
        }
    }

    @Override
    void fold(VectorBatch batch, int[] ordinals, int rows) {
        if (row == null) {
            row = new BatchRow(batch);
        } else {
            row.reset(batch);
        }
        int[] sel = batch.selection();
        for (int i = 0; i < rows; i++) {
            row.position(sel == null ? i : sel[i]);
            groups.get(ordinals[i]).accept(evaluator.evaluate(row));
        }
    }

    @Override
    void merge(GroupFolder other, int[] groupOf, int count) {
        for (int i = 0; i < count; i++) {
            groups.get(groupOf[i]).merge(((RowFolder) other).groups.get(i));
        }
    }

    @Override
    Object result(int group) {
        return groups.get(group).result();
    }
}
