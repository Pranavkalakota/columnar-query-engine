package columnar.plan.optimizer;

import columnar.expr.Expr;
import columnar.expr.UnaryOp;
import columnar.plan.Plan;

/** Row counts from table metadata and fixed selectivity guesses. */
public final class Estimates {

    private Estimates() {
    }

    public static long rows(Plan plan) {
        return switch (plan) {
            case Plan.Scan s -> s.table().rowCount();
            case Plan.FileScan s -> {
                long rows = 0;
                for (int g = 0; g < s.file().rowGroupCount(); g++) {
                    rows += s.file().rowCount(g);
                }
                yield rows;
            }
            case Plan.Filter f -> {
                double fraction = 1;
                for (Expr c : Exprs.conjuncts(f.predicate())) {
                    fraction *= selectivity(c);
                }
                yield scaled(rows(f.input()), fraction);
            }
            case Plan.Project p -> rows(p.input());
            case Plan.Aggregation a -> a.keys().isEmpty() ? 1 : scaled(rows(a.input()), 0.1);
            case Plan.Sort s -> rows(s.input());
            case Plan.Limit l -> Math.min(l.count(), rows(l.input()));
            case Plan.Join j -> Math.max(rows(j.probe()), rows(j.build()));
        };
    }

    /** Never rounds a non-empty input down to zero rows. */
    private static long scaled(long rows, double fraction) {
        return rows == 0 ? 0 : Math.max(1, Math.round(rows * fraction));
    }

    /** The textbook guesses: equality a tenth, a range a third. */
    private static double selectivity(Expr c) {
        return switch (c) {
            case Expr.Binary b -> switch (b.op()) {
                case EQUAL -> 0.1;
                case NOT_EQUAL -> 0.9;
                case LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL -> 1.0 / 3;
                case OR -> Math.min(1, selectivity(b.left()) + selectivity(b.right()));
                default -> 0.5;
            };
            case Expr.In in -> Math.min(0.5, 0.1 * in.values().size());
            case Expr.Like like -> 0.25;
            case Expr.Unary u when u.op() == UnaryOp.IS_NULL -> 0.1;
            case Expr.Literal l -> Boolean.TRUE.equals(l.value()) ? 1 : 0;
            default -> 0.5;
        };
    }
}
