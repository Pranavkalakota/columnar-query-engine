package columnar.expr;

import columnar.types.DataType;
import columnar.types.Schema;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** Gives DECIMAL operands one scale, so kernels add raw longs. */
public final class DecimalScales {

    private DecimalScales() {
    }

    /** Aligns every sum, comparison, branch and list. */
    public static Expr align(Expr expr, Schema schema) {
        return switch (expr) {
            case Expr.Literal l -> l;
            case Expr.ColumnRef c -> c;
            case Expr.Unary u -> new Expr.Unary(u.op(), align(u.input(), schema));
            case Expr.Like like -> new Expr.Like(align(like.input(), schema), like.pattern());
            case Expr.Binary b -> binary(b, schema);
            case Expr.Case c -> cases(c, schema);
            case Expr.In in -> in(in, schema);
        };
    }

    private static Expr binary(Expr.Binary b, Schema schema) {
        Expr l = align(b.left(), schema);
        Expr r = align(b.right(), schema);
        Expr.Binary out = new Expr.Binary(b.op(), l, r);
        boolean sum = b.op() == BinaryOp.ADD || b.op() == BinaryOp.SUBTRACT;
        boolean exact = exact(l.type(schema)) && exact(r.type(schema));
        if (!exact || !(sum || b.op().isComparison()) || !hasDecimal(l, r, schema)) {
            return out;
        }
        int scale = Math.max(l.scale(schema), r.scale(schema));
        return new Expr.Binary(b.op(), to(l, scale, schema), to(r, scale, schema));
    }

    private static Expr cases(Expr.Case c, Schema schema) {
        List<Expr.When> whens = new ArrayList<>();
        for (Expr.When w : c.whens()) {
            whens.add(new Expr.When(align(w.condition(), schema), align(w.value(), schema)));
        }
        Expr otherwise = c.otherwise() == null ? null : align(c.otherwise(), schema);
        Expr.Case out = new Expr.Case(whens, otherwise);
        if (out.type(schema) != DataType.DECIMAL) {
            return out;
        }
        int scale = out.scale(schema);
        List<Expr.When> scaled = new ArrayList<>();
        for (Expr.When w : whens) {
            scaled.add(new Expr.When(w.condition(), to(w.value(), scale, schema)));
        }
        return new Expr.Case(scaled, otherwise == null ? null : to(otherwise, scale, schema));
    }

    private static Expr in(Expr.In in, Schema schema) {
        Expr input = align(in.input(), schema);
        boolean decimal = input.type(schema) == DataType.DECIMAL;
        int scale = input.scale(schema);
        for (Expr.Literal v : in.values()) {
            decimal |= v.type() == DataType.DECIMAL;
            scale = Math.max(scale, v.scale(schema));
        }
        if (!decimal || !exact(input.type(schema))) {
            return new Expr.In(input, in.values());
        }
        List<Expr.Literal> values = new ArrayList<>();
        for (Expr.Literal v : in.values()) {
            values.add(exact(v.type()) ? (Expr.Literal) to(v, scale, schema) : v);
        }
        return new Expr.In(to(input, scale, schema), values);
    }

    /** Integers and DECIMALs; a DOUBLE beside them makes everything DOUBLE. */
    private static boolean exact(DataType type) {
        return type == DataType.INT32 || type == DataType.INT64 || type == DataType.DECIMAL;
    }

    private static boolean hasDecimal(Expr l, Expr r, Schema schema) {
        return l.type(schema) == DataType.DECIMAL || r.type(schema) == DataType.DECIMAL;
    }

    /** Raises an operand to a scale; integers have scale 0. */
    private static Expr to(Expr e, int scale, Schema schema) {
        int own = e.scale(schema);
        boolean integer = e.type(schema) != DataType.DECIMAL;
        if (own == scale && (scale == 0 || !integer)) {
            return e;
        }
        if (e instanceof Expr.Literal l) {
            if (l.value() == null) {
                return Expr.nul(DataType.DECIMAL);
            }
            BigDecimal value = integer ? BigDecimal.valueOf(((Number) l.value()).longValue())
                    : (BigDecimal) l.value();
            return new Expr.Literal(value.setScale(scale), DataType.DECIMAL);
        }
        // Multiplying by 1, written with extra zeros, adds those digits.
        return e.binary(BinaryOp.MULTIPLY, new Expr.Literal(BigDecimal.ONE.setScale(scale - own),
                DataType.DECIMAL));
    }
}
