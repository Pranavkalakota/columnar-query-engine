package columnar.plan.optimizer;

import columnar.expr.Expr;
import java.util.LinkedHashSet;
import java.util.Set;

/** Expression helpers the rules share. */
final class Exprs {

    private Exprs() {
    }

    /** Every column an expression reads. */
    static Set<String> columns(Expr expr) {
        Set<String> out = new LinkedHashSet<>();
        collect(expr, out);
        return out;
    }

    private static void collect(Expr expr, Set<String> out) {
        switch (expr) {
            case Expr.ColumnRef c -> out.add(c.name());
            case Expr.Literal l -> { }
            case Expr.Unary u -> collect(u.input(), out);
            case Expr.Binary b -> {
                collect(b.left(), out);
                collect(b.right(), out);
            }
            case Expr.Case c -> {
                c.whens().forEach(w -> {
                    collect(w.condition(), out);
                    collect(w.value(), out);
                });
                if (c.otherwise() != null) {
                    collect(c.otherwise(), out);
                }
            }
            case Expr.In in -> collect(in.input(), out);
            case Expr.Like like -> collect(like.input(), out);
        }
    }
}
