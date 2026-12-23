package columnar.sql;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.sql.Ast.LiteralKind;
import columnar.sql.Ast.Node;
import columnar.sql.Ast.Pos;
import columnar.types.DataType;
import columnar.types.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Turns AST expressions into engine expressions, typing each node. */
final class ExprTranslator {

    static final Set<String> AGGREGATES = Set.of("SUM", "COUNT", "AVG", "MIN", "MAX");

    /** Replaces a node before default translation; null declines. */
    interface Rewrite {
        Expr rewrite(Node node);
    }

    private final Schema schema;
    private final Function<Ast.Column, String> resolve;
    private final String clause;
    private final Rewrite rewrite;

    ExprTranslator(Schema schema, Function<Ast.Column, String> resolve, String clause, Rewrite rewrite) {
        this.schema = schema;
        this.resolve = resolve;
        this.clause = clause;
        this.rewrite = rewrite;
    }

    static boolean hasAggregate(Node node) {
        return node instanceof Ast.Call c && AGGREGATES.contains(c.name())
                || children(node).stream().anyMatch(ExprTranslator::hasAggregate);
    }

    /** The outermost aggregate calls in a node. */
    static void aggregateCalls(Node node, List<Ast.Call> out) {
        if (node instanceof Ast.Call c && AGGREGATES.contains(c.name())) {
            out.add(c);
        } else {
            children(node).forEach(child -> aggregateCalls(child, out));
        }
    }

    private static List<Node> children(Node node) {
        List<Node> out = new ArrayList<>();
        switch (node) {
            case Ast.Call c -> out.addAll(c.args());
            case Ast.Negate n -> out.add(n.input());
            case Ast.Not n -> out.add(n.input());
            case Ast.Binary b -> out.addAll(List.of(b.left(), b.right()));
            case Ast.IsNull i -> out.add(i.input());
            case Ast.Between b -> out.addAll(List.of(b.input(), b.low(), b.high()));
            case Ast.In i -> {
                out.add(i.input());
                out.addAll(i.values());
            }
            case Ast.Like l -> out.addAll(List.of(l.input(), l.pattern()));
            case Ast.Case c -> {
                c.whens().forEach(w -> out.addAll(List.of(w.condition(), w.value())));
                if (c.otherwise() != null) {
                    out.add(c.otherwise());
                }
            }
            case Ast.Cast c -> out.add(c.input());
            case Ast.Column c -> { }
            case Ast.Star s -> { }
            case Ast.Literal l -> { }
        }
        return out;
    }

    Expr translate(Node node) {
        Expr rewritten = rewrite.rewrite(node);
        if (rewritten != null) {
            return rewritten;
        }
        Expr expr = switch (node) {
            case Ast.Column c -> Expr.col(resolve.apply(c));
            case Ast.Star s -> throw SqlException.at(s.pos(), "* is only allowed in the select list and COUNT(*)");
            case Ast.Literal l -> literal(l, null);
            case Ast.Negate n -> negate(n);
            case Ast.Not n -> Expr.not(typedOrNull(n.input(), DataType.BOOLEAN));
            case Ast.Binary b -> binary(b);
            case Ast.IsNull i -> {
                Expr input = typedOrNull(i.input(), DataType.INT32);
                yield i.negated() ? input.isNotNull() : input.isNull();
            }
            case Ast.Between b -> {
                Node both = new Ast.Binary(BinaryOp.AND,
                        new Ast.Binary(BinaryOp.GREATER_OR_EQUAL, b.input(), b.low(), b.pos()),
                        new Ast.Binary(BinaryOp.LESS_OR_EQUAL, b.input(), b.high(), b.pos()), b.pos());
                yield translate(b.negated() ? new Ast.Not(both, b.pos()) : both);
            }
            case Ast.In i -> in(i);
            case Ast.Like l -> {
                if (!(l.pattern() instanceof Ast.Literal p) || p.kind() != LiteralKind.STRING) {
                    throw SqlException.at(l.pattern().pos(), "LIKE needs a constant string pattern");
                }
                Expr like = typedOrNull(l.input(), DataType.VARCHAR).like((String) p.value());
                yield l.negated() ? Expr.not(like) : like;
            }
            case Ast.Case c -> caseExpr(c);
            case Ast.Cast c -> cast(c);
            case Ast.Call c -> throw SqlException.at(c.pos(), AGGREGATES.contains(c.name())
                    ? "aggregate function " + c.name() + " is not allowed in " + clause
                    : "unknown function " + c.name());
        };
        return typed(expr, node.pos());
    }

    /** Type-checks a node now, so errors point at it. */
    private Expr typed(Expr expr, Pos pos) {
        try {
            expr.type(schema);
            return expr;
        } catch (IllegalArgumentException e) {
            throw SqlException.at(pos, "type mismatch: " + e.getMessage());
        }
    }

    DataType type(Expr expr) {
        return expr.type(schema);
    }

    private static boolean isNull(Node node) {
        return node instanceof Ast.Literal l && l.kind() == LiteralKind.NULL;
    }

    /** An untyped NULL takes the type its neighbour gives it. */
    private Expr typedOrNull(Node node, DataType ifNull) {
        return isNull(node) ? Expr.nul(ifNull) : translate(node);
    }

    private static Expr.Literal literal(Ast.Literal l, DataType nullType) {
        return switch (l.kind()) {
            case INTEGER -> Expr.lit((Long) l.value());
            case DECIMAL -> l.value() instanceof BigDecimal d ? new Expr.Literal(d, DataType.DECIMAL)
                    : Expr.lit((Double) l.value());
            case STRING -> Expr.lit((String) l.value());
            case DATE -> Expr.date(l.value().toString());
            case BOOLEAN -> Expr.lit((Boolean) l.value());
            case NULL -> Expr.nul(nullType == null ? DataType.INT32 : nullType);
        };
    }

    /** Folds a minus sign into a numeric literal. */
    private Expr negate(Ast.Negate n) {
        if (n.input() instanceof Ast.Literal l && l.kind() == LiteralKind.INTEGER) {
            return Expr.lit(-(Long) l.value());
        }
        if (n.input() instanceof Ast.Literal l && l.kind() == LiteralKind.DECIMAL) {
            return l.value() instanceof BigDecimal d ? new Expr.Literal(d.negate(), DataType.DECIMAL)
                    : Expr.lit(-(Double) l.value());
        }
        return typedOrNull(n.input(), DataType.INT32).negate();
    }

    private Expr binary(Ast.Binary b) {
        DataType fallback = b.op().isLogical() ? DataType.BOOLEAN : DataType.INT32;
        Expr left = isNull(b.left()) ? null : translate(b.left());
        Expr right = isNull(b.right()) ? null : translate(b.right());
        if (left == null) {
            left = Expr.nul(right == null || b.op().isLogical() ? fallback : type(right));
        }
        if (right == null) {
            right = Expr.nul(b.op().isLogical() ? fallback : type(left));
        }
        if (b.op().isComparison()) {
            left = dateFromString(left, right);
            right = dateFromString(right, left);
        }
        if (b.op() == BinaryOp.OR) {
            Expr merged = mergeEqualities(left, right);
            if (merged != null) {
                return merged;
            }
        }
        return left.binary(b.op(), right);
    }

    /** A string constant compared with a date becomes a date. */
    private Expr dateFromString(Expr side, Expr other) {
        if (side instanceof Expr.Literal l && l.type() == DataType.VARCHAR && l.value() != null
                && type(other) == DataType.DATE) {
            Expr date = castConstant(l.value(), DataType.VARCHAR, DataType.DATE);
            return date == null ? side : date;
        }
        return side;
    }

    /** Equalities on one column joined by OR become IN. */
    private static Expr mergeEqualities(Expr left, Expr right) {
        Expr.In l = asIn(left);
        Expr.In r = asIn(right);
        if (l == null || r == null || !l.input().equals(r.input())) {
            return null;
        }
        List<Expr.Literal> values = new ArrayList<>(l.values());
        values.addAll(r.values());
        return new Expr.In(l.input(), values);
    }

    private static Expr.In asIn(Expr e) {
        if (e instanceof Expr.In in) {
            return in;
        }
        if (e instanceof Expr.Binary b && b.op() == BinaryOp.EQUAL) {
            if (b.right() instanceof Expr.Literal lit && !(b.left() instanceof Expr.Literal)) {
                return new Expr.In(b.left(), List.of(lit));
            }
            if (b.left() instanceof Expr.Literal lit && !(b.right() instanceof Expr.Literal)) {
                return new Expr.In(b.right(), List.of(lit));
            }
        }
        return null;
    }

    private Expr in(Ast.In i) {
        if (!i.values().stream().allMatch(v -> isNull(v) || translate(v) instanceof Expr.Literal)) {
            return translate(asEqualities(i));
        }
        Expr input = typedOrNull(i.input(), DataType.INT32);
        List<Expr.Literal> values = new ArrayList<>();
        for (Node value : i.values()) {
            Expr translated = isNull(value) ? Expr.nul(type(input)) : translate(value);
            values.add((Expr.Literal) translated);
        }
        Expr in = input.in(values.toArray(Expr.Literal[]::new));
        return i.negated() ? Expr.not(in) : in;
    }

    /** An IN list with columns is an OR of equalities. */
    private static Node asEqualities(Ast.In i) {
        Node any = null;
        for (Node value : i.values()) {
            Node equal = new Ast.Binary(BinaryOp.EQUAL, i.input(), value, value.pos());
            any = any == null ? equal : new Ast.Binary(BinaryOp.OR, any, equal, i.pos());
        }
        return i.negated() ? new Ast.Not(any, i.pos()) : any;
    }

    private Expr caseExpr(Ast.Case c) {
        DataType type = null;
        for (Ast.When w : c.whens()) {
            if (!isNull(w.value()) && type == null) {
                type = type(translate(w.value()));
            }
        }
        if (type == null && c.otherwise() != null && !isNull(c.otherwise())) {
            type = type(translate(c.otherwise()));
        }
        DataType valueType = type == null ? DataType.INT32 : type;
        List<Expr.When> whens = new ArrayList<>();
        for (Ast.When w : c.whens()) {
            whens.add(Expr.when(typedOrNull(w.condition(), DataType.BOOLEAN), typedOrNull(w.value(), valueType)));
        }
        return Expr.cases(whens, c.otherwise() == null ? null : typedOrNull(c.otherwise(), valueType));
    }

    /** Casts constants; column casts must be no-ops. */
    private Expr cast(Ast.Cast c) {
        DataType target = switch (c.type()) {
            case "INTEGER", "INT", "INT4", "SIGNED" -> DataType.INT32;
            case "BIGINT", "INT8", "LONG" -> DataType.INT64;
            case "DOUBLE", "FLOAT8" -> DataType.DOUBLE;
            case "VARCHAR", "TEXT", "STRING" -> DataType.VARCHAR;
            case "DATE" -> DataType.DATE;
            case "BOOLEAN", "BOOL" -> DataType.BOOLEAN;
            default -> throw SqlException.at(c.pos(), "unknown type " + c.type());
        };
        if (isNull(c.input())) {
            return Expr.nul(target);
        }
        Expr input = translate(c.input());
        DataType from = type(input);
        if (from == target) {
            return input;
        }
        if (input instanceof Expr.Literal l) {
            Expr folded = castConstant(l.value(), from, target);
            if (folded != null) {
                return folded;
            }
        }
        throw SqlException.at(c.pos(), "cannot CAST " + from + " to " + target + " here; only constants convert");
    }

    private static Expr castConstant(Object value, DataType from, DataType target) {
        try {
            return switch (target) {
                case DATE -> from == DataType.VARCHAR ? Expr.date(LocalDate.parse(((String) value).trim()).toString())
                        : null;
                case DOUBLE -> from.isNumeric() ? Expr.lit(((Number) value).doubleValue())
                        : from == DataType.VARCHAR ? Expr.lit(Double.parseDouble(((String) value).trim())) : null;
                case INT32 -> from == DataType.INT64 && (long) value == (int) (long) value
                        ? new Expr.Literal((int) (long) value, DataType.INT32) : null;
                case INT64 -> from == DataType.INT32 ? Expr.lit(((Number) value).longValue())
                        : from == DataType.VARCHAR ? Expr.lit(Long.parseLong(((String) value).trim())) : null;
                default -> null;
            };
        } catch (NumberFormatException | DateTimeParseException e) {
            return null;
        }
    }
}
