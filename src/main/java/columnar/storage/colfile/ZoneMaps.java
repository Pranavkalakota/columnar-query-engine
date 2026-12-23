package columnar.storage.colfile;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.UnaryOp;
import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Field;
import columnar.types.Ordering;
import columnar.types.Schema;
import java.math.BigDecimal;
import java.util.function.IntFunction;

/** Decides from zone maps whether a row group can match. */
public final class ZoneMaps {

    /** Which truth values a predicate can take in the group. */
    private record Outcomes(boolean canTrue, boolean canFalse, boolean canNull) {

        Outcomes not() {
            return new Outcomes(canFalse, canTrue, canNull);
        }
    }

    private static final Outcomes ANY = new Outcomes(true, true, true);
    private static final Outcomes ONLY_NULL = new Outcomes(false, false, true);

    private final Schema schema;
    private final IntFunction<ChunkStats> stats;
    private final int rows;

    private ZoneMaps(Schema schema, IntFunction<ChunkStats> stats, int rows) {
        this.schema = schema;
        this.stats = stats;
        this.rows = rows;
    }

    /** False only when no row can make the predicate TRUE. */
    public static boolean mayMatch(Expr predicate, Schema schema, IntFunction<ChunkStats> stats, int rows) {
        return rows > 0 && new ZoneMaps(schema, stats, rows).outcomes(predicate).canTrue();
    }

    private Outcomes outcomes(Expr e) {
        return switch (e) {
            case Expr.Literal l when l.value() instanceof Boolean b -> new Outcomes(b, !b, false);
            case Expr.Literal l when l.value() == null -> ONLY_NULL;
            case Expr.ColumnRef c when c.type(schema) == DataType.BOOLEAN && stats(c) == null -> ANY;
            case Expr.ColumnRef c when c.type(schema) == DataType.BOOLEAN -> {
                ChunkStats s = stats(c);
                yield new Outcomes(Boolean.TRUE.equals(s.max()), Boolean.FALSE.equals(s.min()), s.nullCount() > 0);
            }
            case Expr.Unary u when u.op() == UnaryOp.NOT -> outcomes(u.input()).not();
            case Expr.Unary u when u.op() == UnaryOp.IS_NULL -> isNull(u.input());
            case Expr.Unary u when u.op() == UnaryOp.IS_NOT_NULL -> isNull(u.input()).not();
            case Expr.Binary b when b.op().isLogical() -> logical(b);
            case Expr.Binary b when b.op().isComparison() -> comparison(b);
            default -> ANY;
        };
    }

    private ChunkStats stats(Expr.ColumnRef c) {
        return stats.apply(schema.requireIndexOf(c.name()));
    }

    /** Outcomes of "x IS NULL", which is never NULL itself. */
    private Outcomes isNull(Expr x) {
        return switch (x) {
            case Expr.Literal l -> new Outcomes(l.value() == null, l.value() != null, false);
            case Expr.ColumnRef c when stats(c) == null -> new Outcomes(true, true, false);
            case Expr.ColumnRef c -> {
                int nulls = stats(c).nullCount();
                yield new Outcomes(nulls > 0, nulls < rows, false);
            }
            default -> {
                if (x.type(schema) != DataType.BOOLEAN) {
                    yield new Outcomes(true, true, false);
                }
                Outcomes o = outcomes(x);
                yield new Outcomes(o.canNull(), o.canTrue() || o.canFalse(), false);
            }
        };
    }

    /** Loses row correlation, so it only over-approximates. */
    private Outcomes logical(Expr.Binary b) {
        Outcomes l = outcomes(b.left());
        Outcomes r = outcomes(b.right());
        boolean nulls = l.canNull() || r.canNull();
        return b.op() == BinaryOp.AND
                ? new Outcomes(l.canTrue() && r.canTrue(), l.canFalse() || r.canFalse(), nulls)
                : new Outcomes(l.canTrue() || r.canTrue(), l.canFalse() && r.canFalse(), nulls);
    }

    /** Column against literal; NaN is the top of the order. */
    private Outcomes comparison(Expr.Binary b) {
        BinaryOp op = b.op();
        Expr left = b.left();
        Expr right = b.right();
        if (left instanceof Expr.Literal && right instanceof Expr.ColumnRef) {
            left = right;
            right = b.left();
            op = mirror(op);
        }
        if (!(left instanceof Expr.ColumnRef c) || !(right instanceof Expr.Literal literal)) {
            return ANY;
        }
        ChunkStats s = stats(c);
        if (s == null) {
            return literal.value() == null ? ONLY_NULL : ANY;
        }
        if (literal.value() == null || s.nullCount() >= rows) {
            return ONLY_NULL;
        }
        Object value = bound(c, literal.value());
        if (value == null) {
            return ANY;
        }
        Object lo = s.min() != null ? s.min() : Double.valueOf(Double.NaN);
        Object hi = s.hasNaN() ? Double.valueOf(Double.NaN) : s.max();
        int atLo = Ordering.compareValues(lo, value);
        int atHi = Ordering.compareValues(hi, value);
        boolean nulls = s.nullCount() > 0;
        return switch (op) {
            case LESS -> new Outcomes(atLo < 0, atHi >= 0, nulls);
            case LESS_OR_EQUAL -> new Outcomes(atLo <= 0, atHi > 0, nulls);
            case GREATER -> new Outcomes(atHi > 0, atLo <= 0, nulls);
            case GREATER_OR_EQUAL -> new Outcomes(atHi >= 0, atLo < 0, nulls);
            case EQUAL -> new Outcomes(atLo <= 0 && atHi >= 0, atLo != 0 || atHi != 0, nulls);
            default -> new Outcomes(atLo != 0 || atHi != 0, atLo <= 0 && atHi >= 0, nulls);
        };
    }

    /** A DECIMAL bound in the column's unscaled units, or null. */
    private Object bound(Expr.ColumnRef c, Object value) {
        Field field = schema.field(schema.requireIndexOf(c.name()));
        if (field.type() != DataType.DECIMAL) {
            return value;
        }
        if (!(value instanceof BigDecimal d) || d.scale() > field.scale()) {
            return null;
        }
        try {
            return Decimals.unscaled(d, field.scale());
        } catch (ArithmeticException tooBig) {
            return null;
        }
    }

    private static BinaryOp mirror(BinaryOp op) {
        return switch (op) {
            case LESS -> BinaryOp.GREATER;
            case LESS_OR_EQUAL -> BinaryOp.GREATER_OR_EQUAL;
            case GREATER -> BinaryOp.LESS;
            case GREATER_OR_EQUAL -> BinaryOp.LESS_OR_EQUAL;
            default -> op;
        };
    }
}
