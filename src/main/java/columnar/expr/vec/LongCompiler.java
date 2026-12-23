package columnar.expr.vec;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.UnaryOp;
import columnar.types.DataType;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.math.BigDecimal;
import java.util.Arrays;

/** Compiles integer CASE, and exact DECIMAL arithmetic, to kernels. */
public final class LongCompiler {

    private LongCompiler() {
    }

    public static LongKernel compile(Expr expr, Schema schema) {
        DataType type = expr.type(schema);
        if (type != DataType.INT32 && type != DataType.INT64 && type != DataType.DECIMAL) {
            throw new UnsupportedOperationException("expected an integer expression, got " + type);
        }
        return node(expr, schema);
    }

    private static LongKernel node(Expr expr, Schema schema) {
        return switch (expr) {
            case Expr.Literal l when l.value() instanceof BigDecimal d -> new Constant(d.unscaledValue().longValueExact());
            case Expr.Literal l when l.value() instanceof Number value -> new Constant(value.longValue());
            case Expr.ColumnRef ref when schema.type(schema.requireIndexOf(ref.name())) == DataType.INT32 ->
                    new Column(schema.requireIndexOf(ref.name()), false);
            case Expr.ColumnRef ref when schema.type(schema.requireIndexOf(ref.name())).storage() == DataType.INT64 ->
                    new Column(schema.requireIndexOf(ref.name()), true);
            case Expr.Binary b when b.op().isArithmetic() && b.type(schema) == DataType.DECIMAL
                    && b.op() != BinaryOp.DIVIDE ->
                    new ExactArith(b.op(), node(b.left(), schema), node(b.right(), schema));
            case Expr.Unary u when u.op() == UnaryOp.NEGATE && u.type(schema) == DataType.DECIMAL ->
                    new ExactArith(BinaryOp.SUBTRACT, new Constant(0), node(u.input(), schema));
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

    /** Throws on valid-row overflow; NULL rows may hold junk. */
    private static final class ExactArith implements LongKernel {
        private final BinaryOp op;
        private final LongKernel left;
        private final LongKernel right;
        private long[] scratch = new long[0];
        private boolean[] scratchValid = new boolean[0];

        ExactArith(BinaryOp op, LongKernel left, LongKernel right) {
            this.op = op;
            this.left = left;
            this.right = right;
        }

        @Override
        public boolean evaluate(VectorBatch batch, int[] sel, int n, long[] out, boolean[] valid) {
            if (scratch.length < n) {
                scratch = new long[n];
                scratchValid = new boolean[n];
            }
            boolean leftAll = left.evaluate(batch, sel, n, out, valid);
            boolean rightAll = right.evaluate(batch, sel, n, scratch, scratchValid);
            boolean all = leftAll && rightAll;
            if (!all) {
                for (int i = 0; i < n; i++) {
                    valid[i] = (leftAll || valid[i]) && (rightAll || scratchValid[i]);
                }
            }
            if (combine(n, out)) {
                // Rare: recompute the left side to find a valid overflow.
                long[] a = new long[n];
                left.evaluate(batch, sel, n, a, new boolean[n]);
                for (int i = 0; i < n; i++) {
                    if ((all || valid[i]) && overflows(a[i], scratch[i])) {
                        throw new ArithmeticException("DECIMAL overflow in " + op);
                    }
                }
            }
            return all;
        }

        private boolean overflows(long a, long b) {
            return switch (op) {
                case ADD -> ((a ^ (a + b)) & (b ^ (a + b))) < 0;
                case SUBTRACT -> ((a ^ b) & (a ^ (a - b))) < 0;
                default -> Math.multiplyHigh(a, b) != (a * b) >> 63;
            };
        }

        /** True if any row, valid or not, overflowed. */
        private boolean combine(int n, long[] out) {
            long[] b = scratch;
            long bad = 0;
            switch (op) {
                case ADD -> {
                    for (int i = 0; i < n; i++) {
                        long s = out[i] + b[i];
                        bad |= (out[i] ^ s) & (b[i] ^ s);
                        out[i] = s;
                    }
                }
                case SUBTRACT -> {
                    for (int i = 0; i < n; i++) {
                        long s = out[i] - b[i];
                        bad |= (out[i] ^ b[i]) & (out[i] ^ s);
                        out[i] = s;
                    }
                }
                default -> {
                    for (int i = 0; i < n; i++) {
                        long p = out[i] * b[i];
                        bad |= Math.multiplyHigh(out[i], b[i]) ^ (p >> 63);
                        out[i] = p;
                    }
                    return bad != 0;
                }
            }
            return bad < 0;
        }
    }
}
