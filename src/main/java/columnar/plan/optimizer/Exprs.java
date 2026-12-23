package columnar.plan.optimizer;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Expression helpers the rules share. */
public final class Exprs {

    private Exprs() {
    }

    /** Every column an expression reads. */
    public static Set<String> columns(Expr expr) {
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

    /** Splits a predicate on its top-level ANDs. */
    static List<Expr> conjuncts(Expr predicate) {
        List<Expr> out = new ArrayList<>();
        split(predicate, out);
        return out;
    }

    private static void split(Expr e, List<Expr> out) {
        if (e instanceof Expr.Binary b && b.op() == BinaryOp.AND) {
            split(b.left(), out);
            split(b.right(), out);
        } else {
            out.add(e);
        }
    }

    /** ANDs the list together; null when it is empty. */
    static Expr and(List<Expr> conjuncts) {
        Expr out = null;
        for (Expr c : conjuncts) {
            out = out == null ? c : out.binary(BinaryOp.AND, c);
        }
        return out;
    }

    /** Replaces column references with the mapped expressions. */
    static Expr substitute(Expr expr, Map<String, Expr> map) {
        return switch (expr) {
            case Expr.ColumnRef c -> map.getOrDefault(c.name(), c);
            case Expr.Literal l -> l;
            case Expr.Unary u -> new Expr.Unary(u.op(), substitute(u.input(), map));
            case Expr.Binary b -> new Expr.Binary(b.op(), substitute(b.left(), map), substitute(b.right(), map));
            case Expr.Case c -> new Expr.Case(c.whens().stream().map(w -> Expr.when(
                    substitute(w.condition(), map), substitute(w.value(), map))).toList(),
                    c.otherwise() == null ? null : substitute(c.otherwise(), map));
            case Expr.In in -> new Expr.In(substitute(in.input(), map), in.values());
            case Expr.Like like -> new Expr.Like(substitute(like.input(), map), like.pattern());
        };
    }
}
