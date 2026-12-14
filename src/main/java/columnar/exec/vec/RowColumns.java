package columnar.exec.vec;

import columnar.exec.row.BatchRow;
import columnar.expr.RowEvaluator;
import columnar.types.DataType;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;

/** Computes a column with no kernel, one selected row at a time. */
final class RowColumns {

    private final RowEvaluator evaluator;
    private final DataType type;
    private BatchRow row;

    RowColumns(RowEvaluator evaluator) {
        this.evaluator = evaluator;
        this.type = evaluator.type();
    }

    /** Values land at their physical rows; unselected rows are NULL. */
    ColumnVector compute(VectorBatch batch) {
        if (row == null) {
            row = new BatchRow(batch);
        } else {
            row.reset(batch);
        }
        int rows = batch.rowCount();
        Object[] values = new Object[rows];
        int[] sel = batch.selection();
        int n = batch.selectedCount();
        for (int i = 0; i < n; i++) {
            int r = sel == null ? i : sel[i];
            row.position(r);
            values[r] = evaluator.evaluate(row);
        }
        return fill(values, rows);
    }

    private ColumnVector fill(Object[] values, int rows) {
        if (type == DataType.VARCHAR) {
            StringVector out = new StringVector(Math.max(rows, 1));
            for (Object v : values) {
                if (v == null) {
                    out.appendNull();
                } else {
                    out.append((String) v);
                }
            }
            return out;
        }
        ColumnVector out = switch (type) {
            case INT32 -> IntVector.ints(Math.max(rows, 1));
            case DATE -> IntVector.dates(Math.max(rows, 1));
            case INT64 -> new LongVector(Math.max(rows, 1));
            case DOUBLE -> new DoubleVector(Math.max(rows, 1));
            case BOOLEAN -> new BooleanVector(Math.max(rows, 1));
            case VARCHAR -> throw new AssertionError();
        };
        for (int r = 0; r < rows; r++) {
            Object v = values[r];
            if (v == null) {
                out.setNull(r);
                continue;
            }
            switch (out) {
                case IntVector ints -> ints.set(r, (Integer) v);
                case LongVector longs -> longs.set(r, (Long) v);
                case DoubleVector doubles -> doubles.set(r, (Double) v);
                case BooleanVector bools -> bools.set(r, (Boolean) v);
                default -> throw new AssertionError(out);
            }
        }
        return out;
    }
}
