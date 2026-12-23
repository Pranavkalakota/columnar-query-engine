package columnar.expr;

import columnar.exec.row.Row;
import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Ordering;
import columnar.types.Schema;
import java.math.BigDecimal;
import java.util.IdentityHashMap;
import java.util.Map;

/** Interprets an expression one row at a time. */
public final class RowEvaluator {

    private record Column(int index, DataType type) {}
    private final Expr expr;
    private final DataType type;
    private final Map<Expr, DataType> nodeTypes = new IdentityHashMap<>();
    private final Map<Expr, Column> columns = new IdentityHashMap<>();
    private final Map<Expr, LikePattern> patterns = new IdentityHashMap<>();
    private final Map<Expr, Integer> scales = new IdentityHashMap<>();
    /** DECIMAL constants as unscaled longs, unboxed once. */
    private final Map<Expr, Long> unscaled = new IdentityHashMap<>();

    public RowEvaluator(Expr expr, Schema schema) {
        this.expr = DecimalScales.align(expr, schema);
        this.type = this.expr.type(schema);
        resolve(this.expr, schema);
    }

    public DataType type() {
        return type;
    }

    private void resolve(Expr e, Schema schema) {
        nodeTypes.put(e, e.type(schema));
        if (nodeTypes.get(e) == DataType.DECIMAL) {
            scales.put(e, e.scale(schema));
        }
        switch (e) {
            case Expr.ColumnRef c -> {
                int index = schema.requireIndexOf(c.name());
                columns.put(c, new Column(index, schema.type(index)));
            }
            case Expr.Binary b -> {
                resolve(b.left(), schema);
                resolve(b.right(), schema);
            }
            case Expr.Unary u -> resolve(u.input(), schema);
            case Expr.Literal l -> {
                if (l.value() instanceof BigDecimal d) {
                    unscaled.put(l, d.unscaledValue().longValueExact());
                }
            }
            case Expr.Case c -> {
                for (Expr.When when : c.whens()) {
                    resolve(when.condition(), schema);
                    resolve(when.value(), schema);
                }
                if (c.otherwise() != null) {
                    resolve(c.otherwise(), schema);
                }
            }
            case Expr.In in -> {
                resolve(in.input(), schema);
                in.values().forEach(v -> resolve(v, schema));
            }
            case Expr.Like like -> {
                resolve(like.input(), schema);
                patterns.put(like, new LikePattern(like.pattern()));
            }
        }
    }

    /** Evaluates against a row, returning null for SQL NULL. */
    public Object evaluate(Row row) {
        return eval(expr, row);
    }

    private Object eval(Expr e, Row row) {
        return switch (e) {
            case Expr.Literal l -> constant(l);
            case Expr.ColumnRef c -> read(columns.get(c), row);
            case Expr.Binary b -> evalBinary(b, row);
            case Expr.Unary u -> evalUnary(u, row);
            case Expr.Case c -> evalCase(c, row);
            case Expr.In in -> evalIn(in, row);
            case Expr.Like like -> {
                Object value = eval(like.input(), row);
                yield value == null ? null : patterns.get(like).matches((String) value);
            }
        };
    }

    /** A NULL condition falls through, like FALSE. */
    private Object evalCase(Expr.Case c, Row row) {
        for (Expr.When when : c.whens()) {
            if (Boolean.TRUE.equals(eval(when.condition(), row))) {
                return as(when.value(), eval(when.value(), row), nodeTypes.get(c));
            }
        }
        return c.otherwise() == null ? null : as(c.otherwise(), eval(c.otherwise(), row), nodeTypes.get(c));
    }

    private Object constant(Expr.Literal l) {
        return l.value() instanceof BigDecimal ? unscaled.get(l) : l.value();
    }

    /** Converts a value from its node's type to another. */
    private Object as(Expr from, Object value, DataType type) {
        if (value instanceof Long l && type == DataType.DOUBLE && nodeTypes.get(from) == DataType.DECIMAL) {
            return Decimals.toDouble(l, scales.get(from));
        }
        return widened(value, type);
    }

    /** Every branch yields the CASE's own type. */
    private static Object widened(Object value, DataType type) {
        return switch (value) {
            case Integer i when type == DataType.INT64 || type == DataType.DECIMAL -> (long) i;
            case Integer i when type == DataType.DOUBLE -> (double) i;
            case Long l when type == DataType.DOUBLE -> (double) l;
            case null, default -> value;
        };
    }

    /** A miss with NULL in the list is NULL. */
    private Object evalIn(Expr.In in, Row row) {
        Object value = eval(in.input(), row);
        if (value == null) {
            return null;
        }
        boolean sawNull = false;
        boolean decimal = nodeTypes.get(in.input()) == DataType.DECIMAL;
        for (Expr.Literal candidate : in.values()) {
            Object against = decimal ? constant(candidate) : candidate.value();
            Object probe = decimal && against instanceof Double ? as(in.input(), value, DataType.DOUBLE) : value;
            if (candidate.value() == null) {
                sawNull = true;
            } else if (Ordering.compareValues(probe, against) == 0) {
                return true;
            }
        }
        return sawNull ? null : false;
    }

    /** NOT NULL is NULL; negation never wraps past the range. */
    private Object evalUnary(Expr.Unary u, Row row) {
        Object value = eval(u.input(), row);
        return switch (u.op()) {
            case IS_NULL -> value == null;
            case IS_NOT_NULL -> value != null;
            case NOT -> value == null ? null : !(Boolean) value;
            case NEGATE -> switch (value) {
                case null -> null;
                case Double d -> -d;
                case Integer i -> Math.negateExact(i);
                case Long l -> Math.negateExact(l);
                default -> throw new IllegalArgumentException("cannot negate " + value);
            };
        };
    }

    /** A DATE reads as its epoch day. */
    private static Object read(Column c, Row row) {
        if (row.isNull(c.index())) {
            return null;
        }
        return switch (c.type()) {
            case INT32, DATE -> row.getInt(c.index());
            case INT64, DECIMAL -> row.getLong(c.index());
            case DOUBLE -> row.getDouble(c.index());
            case BOOLEAN -> row.getBoolean(c.index());
            case VARCHAR -> row.getString(c.index());
        };
    }

    private Object evalBinary(Expr.Binary b, Row row) {
        if (b.op().isLogical()) {
            return evalLogical(b, row);
        }
        Object l = eval(b.left(), row);
        Object r = eval(b.right(), row);
        if (l == null || r == null) {
            return null;
        }
        DataType lt = nodeTypes.get(b.left());
        DataType rt = nodeTypes.get(b.right());
        // A DECIMAL beside a DOUBLE is compared as a double.
        if (lt == DataType.DOUBLE && rt == DataType.DECIMAL || lt == DataType.DECIMAL && rt == DataType.DOUBLE) {
            l = as(b.left(), l, DataType.DOUBLE);
            r = as(b.right(), r, DataType.DOUBLE);
        }
        return b.op().isComparison() ? compare(b.op(), l, r) : arithmetic(b, l, r);
    }

    /** Three-valued AND and OR. */
    private Object evalLogical(Expr.Binary b, Row row) {
        boolean and = b.op() == BinaryOp.AND;
        Object l = eval(b.left(), row);
        if (and ? Boolean.FALSE.equals(l) : Boolean.TRUE.equals(l)) {
            return !and;
        }
        Object r = eval(b.right(), row);
        if (and ? Boolean.FALSE.equals(r) : Boolean.TRUE.equals(r)) {
            return !and;
        }
        return (l == null || r == null) ? null : and;
    }

    private static Object compare(BinaryOp op, Object l, Object r) {
        int c = Ordering.compareValues(l, r);
        return switch (op) {
            case EQUAL -> c == 0;
            case NOT_EQUAL -> c != 0;
            case LESS -> c < 0;
            case LESS_OR_EQUAL -> c <= 0;
            case GREATER -> c > 0;
            default -> c >= 0;
        };
    }

    /** Division always lands in the double branch. */
    private Object arithmetic(Expr.Binary node, Object l, Object r) {
        BinaryOp op = node.op();
        DataType type = nodeTypes.get(node);
        if (type == DataType.DOUBLE) {
            double a = ((Number) as(node.left(), l, type)).doubleValue();
            double b = ((Number) as(node.right(), r, type)).doubleValue();
            return switch (op) {
                case ADD -> a + b;
                case SUBTRACT -> a - b;
                case MULTIPLY -> a * b;
                default -> a / b;
            };
        }
        long a = ((Number) l).longValue();
        long b = ((Number) r).longValue();
        if (type == DataType.DECIMAL) {
            return switch (op) {
                case ADD -> Math.addExact(a, b);
                case SUBTRACT -> Math.subtractExact(a, b);
                default -> Math.multiplyExact(a, b);
            };
        }
        long value = switch (op) {
            case ADD -> a + b;
            case SUBTRACT -> a - b;
            default -> a * b;
        };
        return type == DataType.INT32 ? (Object) (int) value : (Object) value;
    }
}
