package columnar.expr.vec;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.UnaryOp;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.Validity;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;

/** Compiles a conjunction into a chain of kernels. */
public final class PredicateCompiler {

    private PredicateCompiler() {
    }

    /** Splits on AND; conjuncts without a kernel run last. */
    public static List<BatchPredicate> compile(Expr predicate, Schema schema) {
        List<Expr> conjuncts = conjuncts(predicate, schema);
        List<BatchPredicate> chain = new ArrayList<>(conjuncts.size());
        List<BatchPredicate> fallbacks = new ArrayList<>();
        for (Expr conjunct : conjuncts) {
            try {
                chain.add(kernel(conjunct, schema));
            } catch (UnsupportedOperationException noKernel) {
                fallbacks.add(new RowPredicate(conjunct, schema));
            }
        }
        chain.addAll(fallbacks);
        return List.copyOf(chain);
    }

    /** True when every conjunct has a kernel behind it. */
    public static boolean supports(Expr predicate, Schema schema) {
        try {
            for (Expr conjunct : conjuncts(predicate, schema)) {
                kernel(conjunct, schema);
            }
            return true;
        } catch (UnsupportedOperationException e) {
            return false;
        }
    }

    private static List<Expr> conjuncts(Expr predicate, Schema schema) {
        DataType type = predicate.type(schema);
        if (type != DataType.BOOLEAN) {
            throw new IllegalArgumentException("a filter needs a boolean predicate, got " + type);
        }
        List<Expr> conjuncts = new ArrayList<>();
        flatten(predicate, conjuncts);
        return conjuncts;
    }

    private static void flatten(Expr expr, List<Expr> out) {
        if (expr instanceof Expr.Binary binary && binary.op() == BinaryOp.AND) {
            flatten(binary.left(), out);
            flatten(binary.right(), out);
            return;
        }
        out.add(expr);
    }

    private static BatchPredicate kernel(Expr expr, Schema schema) {
        if (expr instanceof Expr.In in) {
            return MatchKernels.in(in, false, schema);
        }
        if (expr instanceof Expr.Like like) {
            return MatchKernels.like(like, false, schema);
        }
        if (expr instanceof Expr.Unary unary) {
            return switch (unary.op()) {
                case IS_NULL -> nullCheck(unary.input(), true, schema);
                case IS_NOT_NULL -> nullCheck(unary.input(), false, schema);
                case NOT -> negated(unary.input(), schema);
                default -> throw new UnsupportedOperationException("no kernel for " + expr);
            };
        }
        if (!(expr instanceof Expr.Binary binary) || !binary.op().isComparison()) {
            throw new UnsupportedOperationException("not a comparison: " + expr);
        }
        BinaryOp op = binary.op();
        Expr left = binary.left();
        Expr right = binary.right();
        if (left instanceof Expr.Literal && right instanceof Expr.ColumnRef) {
            Expr swap = left;
            left = right;
            right = swap;
            op = mirror(op);
        }
        if (left instanceof Expr.ColumnRef a && right instanceof Expr.ColumnRef b) {
            return MatchKernels.columns(schema.requireIndexOf(a.name()), schema.requireIndexOf(b.name()), op, schema);
        }
        if (!(left instanceof Expr.ColumnRef ref) || !(right instanceof Expr.Literal literal)) {
            throw new UnsupportedOperationException("expected column against literal: " + expr);
        }
        if (literal.value() == null) {
            throw new UnsupportedOperationException("a NULL literal has no kernel: " + expr);
        }
        int index = schema.requireIndexOf(ref.name());
        return switch (schema.type(index)) {
            case DOUBLE -> new DoubleKernel(index, op, notNaN(((Number) literal.value()).doubleValue(), expr));
            case INT32, DATE -> new IntKernel(index, op, narrow(literal.value(), expr));
            case VARCHAR -> StringCompare.equalTo(index, op, (String) literal.value());
            case DECIMAL -> LongRange.of(index, op, unscaled(literal, schema.field(index), expr));
            default -> throw new UnsupportedOperationException("no kernel for " + schema.type(index));
        };
    }

    /** NOT flips a comparison; exact because doubles order totally. */
    private static BatchPredicate negated(Expr inner, Schema schema) {
        if (inner instanceof Expr.In in) {
            return MatchKernels.in(in, true, schema);
        }
        if (inner instanceof Expr.Like like) {
            return MatchKernels.like(like, true, schema);
        }
        if (inner instanceof Expr.Unary unary) {
            return switch (unary.op()) {
                case NOT -> kernel(unary.input(), schema);
                case IS_NULL -> nullCheck(unary.input(), false, schema);
                case IS_NOT_NULL -> nullCheck(unary.input(), true, schema);
                default -> throw new UnsupportedOperationException("no kernel for NOT " + inner);
            };
        }
        if (inner instanceof Expr.Binary binary && binary.op().isComparison()) {
            return kernel(new Expr.Binary(opposite(binary.op()), binary.left(), binary.right()), schema);
        }
        throw new UnsupportedOperationException("no kernel for NOT " + inner);
    }

    private static BinaryOp opposite(BinaryOp op) {
        return switch (op) {
            case LESS -> BinaryOp.GREATER_OR_EQUAL;
            case LESS_OR_EQUAL -> BinaryOp.GREATER;
            case GREATER -> BinaryOp.LESS_OR_EQUAL;
            case GREATER_OR_EQUAL -> BinaryOp.LESS;
            case EQUAL -> BinaryOp.NOT_EQUAL;
            default -> BinaryOp.EQUAL;
        };
    }

    private static BatchPredicate nullCheck(Expr input, boolean wantNull, Schema schema) {
        if (!(input instanceof Expr.ColumnRef ref)) {
            throw new UnsupportedOperationException("IS NULL needs a column: " + input);
        }
        return new NullCheck(schema.requireIndexOf(ref.name()), wantNull);
    }

    /** The same test with the operands exchanged. */
    private static BinaryOp mirror(BinaryOp op) {
        return switch (op) {
            case LESS -> BinaryOp.GREATER;
            case LESS_OR_EQUAL -> BinaryOp.GREATER_OR_EQUAL;
            case GREATER -> BinaryOp.LESS;
            case GREATER_OR_EQUAL -> BinaryOp.LESS_OR_EQUAL;
            default -> op;
        };
    }

    /** NaN compares unlike other constants, so it gets no kernel. */
    private static double notNaN(double value, Expr expr) {
        if (Double.isNaN(value)) {
            throw new UnsupportedOperationException("a NaN constant has no kernel: " + expr);
        }
        return value;
    }

    /** Scales already match, unless the literal is a DOUBLE. */
    private static long unscaled(Expr.Literal literal, Field field, Expr expr) {
        if (!(literal.value() instanceof java.math.BigDecimal d) || d.scale() != field.scale()) {
            throw new UnsupportedOperationException("needs a DECIMAL literal at the column's scale: " + expr);
        }
        return d.unscaledValue().longValueExact();
    }

    /** Refuses a literal an int column cannot hold exactly. */
    static int narrow(Object value, Expr expr) {
        if (value instanceof Double d && d != Math.rint(d) || value instanceof java.math.BigDecimal) {
            throw new UnsupportedOperationException("fractional literal on an int column: " + expr);
        }
        long exact = ((Number) value).longValue();
        if (exact != (int) exact) {
            throw new UnsupportedOperationException("literal outside int range: " + expr);
        }
        return (int) exact;
    }

    private static void requireOp(BinaryOp op, BinaryOp... supported) {
        for (BinaryOp candidate : supported) {
            if (op == candidate) {
                return;
            }
        }
        throw new UnsupportedOperationException("no kernel for " + op);
    }

    /** A comparison on a double column. */
    private record DoubleKernel(int index, BinaryOp op, double constant) implements BatchPredicate {

        DoubleKernel {
            requireOp(op, BinaryOp.LESS, BinaryOp.LESS_OR_EQUAL, BinaryOp.GREATER, BinaryOp.GREATER_OR_EQUAL);
        }

        @Override
        public int selectAll(VectorBatch batch, int n, int[] out) {
            DoubleVector column = (DoubleVector) batch.column(index);
            double[] values = column.values();
            Validity nulls = column.validity();
            if (Simd.ON) {
                return SimdCompare.doubles(values, op, constant, nulls, n, out);
            }
            return switch (op) {
                case LESS -> DoubleCompare.lt(values, constant, nulls, n, out);
                case LESS_OR_EQUAL -> DoubleCompare.le(values, constant, nulls, n, out);
                case GREATER -> DoubleCompare.gt(values, constant, nulls, n, out);
                default -> DoubleCompare.ge(values, constant, nulls, n, out);
            };
        }

        @Override
        public int selectFrom(VectorBatch batch, int[] sel, int n, int[] out) {
            DoubleVector column = (DoubleVector) batch.column(index);
            double[] values = column.values();
            Validity nulls = column.validity();
            return switch (op) {
                case LESS -> DoubleCompare.lt(values, constant, nulls, sel, n, out);
                case LESS_OR_EQUAL -> DoubleCompare.le(values, constant, nulls, sel, n, out);
                case GREATER -> DoubleCompare.gt(values, constant, nulls, sel, n, out);
                default -> DoubleCompare.ge(values, constant, nulls, sel, n, out);
            };
        }
    }

    /** A comparison on an int or date column. */
    private record IntKernel(int index, BinaryOp op, int constant) implements BatchPredicate {

        IntKernel {
            requireOp(op, BinaryOp.LESS, BinaryOp.LESS_OR_EQUAL, BinaryOp.GREATER, BinaryOp.GREATER_OR_EQUAL);
        }

        @Override
        public int selectAll(VectorBatch batch, int n, int[] out) {
            IntVector column = (IntVector) batch.column(index);
            int[] values = column.values();
            Validity nulls = column.validity();
            if (Simd.ON) {
                return SimdCompare.ints(values, op, constant, nulls, n, out);
            }
            return switch (op) {
                case LESS -> IntCompare.lt(values, constant, nulls, n, out);
                case LESS_OR_EQUAL -> IntCompare.le(values, constant, nulls, n, out);
                case GREATER -> IntCompare.gt(values, constant, nulls, n, out);
                default -> IntCompare.ge(values, constant, nulls, n, out);
            };
        }

        @Override
        public int selectFrom(VectorBatch batch, int[] sel, int n, int[] out) {
            IntVector column = (IntVector) batch.column(index);
            int[] values = column.values();
            Validity nulls = column.validity();
            return switch (op) {
                case LESS -> IntCompare.lt(values, constant, nulls, sel, n, out);
                case LESS_OR_EQUAL -> IntCompare.le(values, constant, nulls, sel, n, out);
                case GREATER -> IntCompare.gt(values, constant, nulls, sel, n, out);
                default -> IntCompare.ge(values, constant, nulls, sel, n, out);
            };
        }
    }
}
