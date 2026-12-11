package columnar.expr.vec;

import static java.nio.charset.StandardCharsets.UTF_8;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.LikePattern;
import columnar.types.DataType;
import columnar.types.Schema;
import columnar.vector.IntVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;

/** IN, LIKE and column-to-column kernels; NULL rows never pass. */
final class MatchKernels {

    private MatchKernels() {
    }

    /** Negated means NOT IN; NULL in the list is refused. */
    static BatchPredicate in(Expr.In in, boolean negated, Schema schema) {
        int index = column(in.input(), schema);
        for (Expr.Literal value : in.values()) {
            if (value.value() == null) {
                throw new UnsupportedOperationException("a NULL in an IN list has no kernel: " + in);
            }
        }
        return switch (schema.type(index)) {
            case VARCHAR -> {
                byte[][] values = new byte[in.values().size()][];
                for (int i = 0; i < values.length; i++) {
                    values[i] = ((String) in.values().get(i).value()).getBytes(UTF_8);
                }
                yield new StringIn(index, values, negated);
            }
            case INT32, DATE -> {
                int[] values = new int[in.values().size()];
                for (int i = 0; i < values.length; i++) {
                    values[i] = PredicateCompiler.narrow(in.values().get(i).value(), in);
                }
                yield new IntIn(index, values, negated);
            }
            default -> throw new UnsupportedOperationException("no IN kernel for " + schema.type(index));
        };
    }

    static BatchPredicate like(Expr.Like like, boolean negated, Schema schema) {
        return new Like(column(like.input(), schema), new LikePattern(like.pattern()), negated);
    }

    /** Two int or date columns of the same type. */
    static BatchPredicate columns(int left, int right, BinaryOp op, Schema schema) {
        DataType type = schema.type(left);
        if (type != schema.type(right) || (type != DataType.INT32 && type != DataType.DATE)) {
            throw new UnsupportedOperationException("no kernel comparing " + type + " with " + schema.type(right));
        }
        return new IntColumns(left, right,
                op == BinaryOp.LESS || op == BinaryOp.LESS_OR_EQUAL || op == BinaryOp.NOT_EQUAL,
                op == BinaryOp.EQUAL || op == BinaryOp.LESS_OR_EQUAL || op == BinaryOp.GREATER_OR_EQUAL,
                op == BinaryOp.GREATER || op == BinaryOp.GREATER_OR_EQUAL || op == BinaryOp.NOT_EQUAL);
    }

    private static int column(Expr input, Schema schema) {
        if (!(input instanceof Expr.ColumnRef ref)) {
            throw new UnsupportedOperationException("expected a column: " + input);
        }
        return schema.requireIndexOf(ref.name());
    }

    /** Both interface calls share one loop. */
    private abstract static class Kernel implements BatchPredicate {
        @Override
        public final int selectAll(VectorBatch batch, int n, int[] out) {
            return select(batch, null, n, out);
        }

        @Override
        public final int selectFrom(VectorBatch batch, int[] sel, int n, int[] out) {
            return select(batch, sel, n, out);
        }

        abstract int select(VectorBatch batch, int[] sel, int n, int[] out);
    }

    private static final class StringIn extends Kernel {
        private final int index;
        private final byte[][] values;
        private final boolean negated;

        StringIn(int index, byte[][] values, boolean negated) {
            this.index = index;
            this.values = values;
            this.negated = negated;
        }

        @Override
        int select(VectorBatch batch, int[] sel, int n, int[] out) {
            StringVector v = (StringVector) batch.column(index);
            byte[] data = v.data();
            int[] offsets = v.offsets();
            boolean checkNulls = v.mayHaveNulls();
            int k = 0;
            for (int i = 0; i < n; i++) {
                int r = sel == null ? i : sel[i];
                if (checkNulls && v.isNull(r)) {
                    continue;
                }
                boolean hit = false;
                for (int j = 0; j < values.length && !hit; j++) {
                    hit = StringCompare.equalAt(data, offsets, r, values[j]);
                }
                if (hit != negated) {
                    out[k++] = r;
                }
            }
            return k;
        }
    }

    private static final class IntIn extends Kernel {
        private final int index;
        private final int[] values;
        private final boolean negated;

        IntIn(int index, int[] values, boolean negated) {
            this.index = index;
            this.values = values;
            this.negated = negated;
        }

        @Override
        int select(VectorBatch batch, int[] sel, int n, int[] out) {
            IntVector v = (IntVector) batch.column(index);
            int[] data = v.values();
            boolean checkNulls = v.mayHaveNulls();
            int k = 0;
            for (int i = 0; i < n; i++) {
                int r = sel == null ? i : sel[i];
                if (checkNulls && v.isNull(r)) {
                    continue;
                }
                boolean hit = false;
                for (int j = 0; j < values.length && !hit; j++) {
                    hit = data[r] == values[j];
                }
                if (hit != negated) {
                    out[k++] = r;
                }
            }
            return k;
        }
    }

    private static final class Like extends Kernel {
        private final int index;
        private final LikePattern pattern;
        private final boolean negated;

        Like(int index, LikePattern pattern, boolean negated) {
            this.index = index;
            this.pattern = pattern;
            this.negated = negated;
        }

        @Override
        int select(VectorBatch batch, int[] sel, int n, int[] out) {
            StringVector v = (StringVector) batch.column(index);
            byte[] data = v.data();
            int[] offsets = v.offsets();
            boolean checkNulls = v.mayHaveNulls();
            int k = 0;
            for (int i = 0; i < n; i++) {
                int r = sel == null ? i : sel[i];
                if (!(checkNulls && v.isNull(r)) && pattern.matches(data, offsets[r], offsets[r + 1]) != negated) {
                    out[k++] = r;
                }
            }
            return k;
        }
    }

    /** Which signs of left minus right pass. */
    private static final class IntColumns extends Kernel {
        private final int left;
        private final int right;
        private final boolean less;
        private final boolean equal;
        private final boolean greater;

        IntColumns(int left, int right, boolean less, boolean equal, boolean greater) {
            this.left = left;
            this.right = right;
            this.less = less;
            this.equal = equal;
            this.greater = greater;
        }

        @Override
        int select(VectorBatch batch, int[] sel, int n, int[] out) {
            IntVector a = (IntVector) batch.column(left);
            IntVector b = (IntVector) batch.column(right);
            int[] x = a.values();
            int[] y = b.values();
            boolean checkNulls = a.mayHaveNulls() || b.mayHaveNulls();
            int k = 0;
            for (int i = 0; i < n; i++) {
                int r = sel == null ? i : sel[i];
                boolean pass = x[r] < y[r] ? less : x[r] == y[r] ? equal : greater;
                if (pass && !(checkNulls && (a.isNull(r) || b.isNull(r)))) {
                    out[k++] = r;
                }
            }
            return k;
        }
    }
}
