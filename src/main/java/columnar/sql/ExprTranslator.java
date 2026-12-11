package columnar.sql;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.sql.Ast.LiteralKind;
import columnar.sql.Ast.Node;
import columnar.sql.Ast.Pos;
import columnar.types.DataType;
import columnar.types.Schema;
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
            case Ast.In i -> throw SqlException.at(i.pos(), "IN is not supported");
            case Ast.Like l -> throw SqlException.at(l.pos(), "LIKE is not supported");
            case Ast.Case c -> throw SqlException.at(c.pos(), "CASE is not supported");
            case Ast.Cast c -> throw SqlException.at(c.pos(), "CAST is not supported");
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
            case DECIMAL -> Expr.lit((Double) l.value());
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
            return Expr.lit(-(Double) l.value());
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
        return left.binary(b.op(), right);
    }

}
