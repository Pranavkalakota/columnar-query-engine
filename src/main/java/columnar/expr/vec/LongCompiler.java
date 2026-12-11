package columnar.expr.vec;

import columnar.expr.Expr;
import columnar.types.DataType;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.Arrays;

/** Compiles constants, columns and CASE over integers. */
public final class LongCompiler {

    private LongCompiler() {
    }

    public static LongKernel compile(Expr expr, Schema schema) {
        DataType type = expr.type(schema);
        if (type != DataType.INT32 && type != DataType.INT64) {
            throw new UnsupportedOperationException("expected an integer expression, got " + type);
        }
        return node(expr, schema);
    }

    private static LongKernel node(Expr expr, Schema schema) {
        return switch (expr) {
            case Expr.Literal l when l.value() instanceof Number value -> new Constant(value.longValue());
            case Expr.ColumnRef ref when schema.type(schema.requireIndexOf(ref.name())) == DataType.INT32 ->
                    new Column(schema.requireIndexOf(ref.name()), false);
            case Expr.ColumnRef ref when schema.type(schema.requireIndexOf(ref.name())) == DataType.INT64 ->
                    new Column(schema.requireIndexOf(ref.name()), true);
            case Expr.Case c -> {
                LongKernel[] values = new LongKernel[c.whens().size() + 1];
                for (int b = 0; b < c.whens().size(); b++) {
                    values[b] = branch(c.whens().get(b).value(), schema);
                }
                values[values.length - 1] = c.otherwise() == null ? null : branch(c.otherwise(), schema);
                yield new Case(new CaseSplit(c, schema), values);
            }
            default -> throw new UnsupportedOperationException("no integer kernel for " + expr);
        };
    }

    private static LongKernel branch(Expr value, Schema schema) {
        return value instanceof Expr.Literal l && l.value() == null ? null : node(value, schema);
    }

    private record Constant(long value) implements LongKernel {
        @Override
        public boolean evaluate(VectorBatch batch, int[] sel, int n, long[] out, boolean[] valid) {
            Arrays.fill(out, 0, n, value);
            return true;
        }
    }

    private record Column(int index, boolean wide) implements LongKernel {
        @Override
        public boolean evaluate(VectorBatch batch, int[] sel, int n, long[] out, boolean[] valid) {
            ColumnVector column = batch.column(index);
            long[] longs = wide ? ((LongVector) column).values() : null;
            int[] ints = wide ? null : ((IntVector) column).values();
            for (int i = 0; i < n; i++) {
                int r = sel == null ? i : sel[i];
                out[i] = wide ? longs[r] : ints[r];
            }
            if (!column.mayHaveNulls()) {
                return true;
            }
            for (int i = 0; i < n; i++) {
                valid[i] = !column.isNull(sel == null ? i : sel[i]);
            }
            return false;
        }
    }

    /** Each branch computes only the rows it claimed. */
    private static final class Case implements LongKernel {
        private final CaseSplit split;
        private final LongKernel[] values;
        private long[] scratch = new long[0];
        private boolean[] scratchValid = new boolean[0];

        Case(CaseSplit split, LongKernel[] values) {
            this.split = split;
            this.values = values;
        }

        @Override
        public boolean evaluate(VectorBatch batch, int[] sel, int n, long[] out, boolean[] valid) {
            if (scratch.length < n) {
                scratch = new long[n];
                scratchValid = new boolean[n];
            }
            split.split(batch, sel, n);
            boolean all = true;
            for (int b = 0; b < values.length; b++) {
                int count = split.counts[b];
                int[] at = split.positions[b];
                if (count == 0) {
                    continue;
                }
                boolean branchAll = values[b] != null
                        && values[b].evaluate(batch, split.rows[b], count, scratch, scratchValid);
                for (int k = 0; k < count; k++) {
                    out[at[k]] = scratch[k];
                    valid[at[k]] = values[b] != null && (branchAll || scratchValid[k]);
                }
                all &= branchAll;
            }
            return all;
        }
    }
}
