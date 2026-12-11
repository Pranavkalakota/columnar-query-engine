package columnar.sql;

import java.util.stream.Collectors;

/** Prints an AST fully parenthesized, for asserting its shape. */
final class SqlPrinter {

    private SqlPrinter() {
    }

    static String print(Ast.Node node) {
        return switch (node) {
            case Ast.Column c -> c.table() == null ? c.name() : c.table() + "." + c.name();
            case Ast.Star s -> s.table() == null ? "*" : s.table() + ".*";
            case Ast.Literal l -> switch (l.kind()) {
                case STRING -> "'" + l.value() + "'";
                case DATE -> "DATE '" + l.value() + "'";
                case NULL -> "NULL";
                default -> String.valueOf(l.value());
            };
            case Ast.Negate n -> "(-" + print(n.input()) + ")";
            case Ast.Not n -> "(NOT " + print(n.input()) + ")";
            case Ast.Binary b -> "(" + print(b.left()) + " " + b.op() + " " + print(b.right()) + ")";
            case Ast.IsNull i -> "(" + print(i.input()) + (i.negated() ? " IS NOT NULL)" : " IS NULL)");
            case Ast.Between b -> "(" + print(b.input()) + (b.negated() ? " NOT" : "") + " BETWEEN "
                    + print(b.low()) + " AND " + print(b.high()) + ")";
            case Ast.In i -> "(" + print(i.input()) + (i.negated() ? " NOT" : "") + " IN ("
                    + i.values().stream().map(SqlPrinter::print).collect(Collectors.joining(", ")) + "))";
            case Ast.Like l -> "(" + print(l.input()) + (l.negated() ? " NOT" : "") + " LIKE " + print(l.pattern()) + ")";
            case Ast.Case c -> "(CASE" + c.whens().stream().map(w -> " WHEN " + print(w.condition()) + " THEN "
                    + print(w.value())).collect(Collectors.joining()) + (c.otherwise() == null ? ""
                    : " ELSE " + print(c.otherwise())) + " END)";
            case Ast.Cast c -> "CAST(" + print(c.input()) + " AS " + c.type() + ")";
            case Ast.Call c -> c.name() + "(" + (c.distinct() ? "DISTINCT " : "")
                    + c.args().stream().map(SqlPrinter::print).collect(Collectors.joining(", ")) + ")";
        };
    }
}
