package columnar.plan.optimizer;

import columnar.expr.Expr;
import columnar.plan.Plan;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Moves each filter conjunct as close to its scan as is safe. */
public final class PredicatePushdown implements Rule {

    @Override
    public String name() {
        return "pushdown";
    }

    @Override
    public Plan apply(Plan plan) {
        return push(plan, List.of());
    }

    /** Rewrites plan with the conjuncts from above applied to it. */
    private Plan push(Plan plan, List<Expr> above) {
        return switch (plan) {
            case Plan.Filter f -> {
                List<Expr> all = new ArrayList<>(above);
                all.addAll(Exprs.conjuncts(f.predicate()));
                yield push(f.input(), all);
            }
            case Plan.Project p -> project(p, above);
            case Plan.Sort s -> new Plan.Sort(push(s.input(), above), s.keys());
            case Plan.Aggregation a -> aggregation(a, above);
            case Plan.Join j -> join(j, above);
            case Plan.Limit l -> filter(new Plan.Limit(push(l.input(), List.of()), l.count()), above);
            case Plan.Scan s -> filter(s, above);
            case Plan.FileScan s -> filter(s, above);
        };
    }

    /** Rewrites conjuncts in terms of the project's input. */
    private Plan project(Plan.Project p, List<Expr> above) {
        Map<String, Expr> defined = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> repeated = names();
        for (int i = 0; i < p.names().size(); i++) {
            if (defined.put(p.names().get(i), p.expressions().get(i)) != null) {
                repeated.add(p.names().get(i));
            }
        }
        List<Expr> down = new ArrayList<>();
        List<Expr> stay = new ArrayList<>();
        for (Expr c : above) {
            if (Exprs.columns(c).stream().anyMatch(repeated::contains)) {
                stay.add(c);
            } else {
                down.add(Exprs.substitute(c, defined));
            }
        }
        return filter(new Plan.Project(push(p.input(), down), p.names(), p.expressions()), stay);
    }

    /** Only key conjuncts pass; with no keys, nothing does. */
    private Plan aggregation(Plan.Aggregation a, List<Expr> above) {
        Set<String> keys = names();
        keys.addAll(a.keys());
        List<Expr> down = new ArrayList<>();
        List<Expr> stay = new ArrayList<>();
        for (Expr c : above) {
            (!keys.isEmpty() && keys.containsAll(Exprs.columns(c)) ? down : stay).add(c);
        }
        return filter(new Plan.Aggregation(push(a.input(), down), a.keys(), a.aggregates()), stay);
    }

    /** Inner joins only, so either side may take its own conjuncts. */
    private Plan join(Plan.Join j, List<Expr> above) {
        Set<String> probe = names();
        probe.addAll(j.probe().schema().names());
        Set<String> build = names();
        build.addAll(j.build().schema().names());
        List<Expr> left = new ArrayList<>();
        List<Expr> right = new ArrayList<>();
        List<Expr> stay = new ArrayList<>();
        for (Expr c : above) {
            Set<String> read = Exprs.columns(c);
            (probe.containsAll(read) ? left : build.containsAll(read) ? right : stay).add(c);
        }
        return filter(new Plan.Join(push(j.probe(), left), push(j.build(), right), j.probeKeys(),
                j.buildKeys()), stay);
    }

    private static Plan filter(Plan plan, Collection<Expr> conjuncts) {
        return conjuncts.isEmpty() ? plan : new Plan.Filter(plan, Exprs.and(List.copyOf(conjuncts)));
    }

    private static Set<String> names() {
        return new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    }
}
