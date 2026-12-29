package columnar.plan.optimizer;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.Expr;
import columnar.plan.Plan;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Joins copy only the columns read above them. */
public final class LateMaterialization implements Rule {

    @Override
    public String name() {
        return "late";
    }

    @Override
    public Plan apply(Plan plan) {
        return late(plan, plan.schema().names());
    }

    private Plan late(Plan plan, Collection<String> needed) {
        return switch (plan) {
            case Plan.Scan s -> s;
            case Plan.FileScan s -> s;
            case Plan.Filter f -> new Plan.Filter(late(f.input(), with(needed, f.predicate())), f.predicate());
            case Plan.Project p -> {
                Set<String> uses = names(List.of());
                p.expressions().forEach(e -> uses.addAll(Exprs.columns(e)));
                yield new Plan.Project(late(p.input(), uses), p.names(), p.expressions());
            }
            case Plan.Aggregation a -> {
                Set<String> uses = names(a.keys());
                a.aggregates().stream().map(Aggregate::input).filter(x -> x != null)
                        .forEach(x -> uses.addAll(Exprs.columns(x)));
                yield new Plan.Aggregation(late(a.input(), uses), a.keys(), a.aggregates());
            }
            case Plan.Sort s -> {
                Set<String> uses = names(needed);
                s.keys().stream().map(SortKey::column).forEach(uses::add);
                yield new Plan.Sort(late(s.input(), uses), s.keys());
            }
            case Plan.Limit l -> new Plan.Limit(late(l.input(), needed), l.count());
            case Plan.Join j -> {
                Set<String> uses = names(needed);
                uses.addAll(j.probeKeys());
                uses.addAll(j.buildKeys());
                yield j.over(narrow(late(j.probe(), uses), uses), narrow(late(j.build(), uses), uses));
            }
        };
    }

    /** Drops columns nobody above reads, sharing the rest. */
    private static Plan narrow(Plan plan, Set<String> uses) {
        List<String> all = plan.schema().names();
        if (all.stream().allMatch(uses::contains)) {
            return plan;
        }
        List<String> keep = all.stream().filter(uses::contains).toList();
        return new Plan.Project(plan, keep, keep.stream().<Expr>map(Expr.ColumnRef::new).toList());
    }

    private static Set<String> with(Collection<String> needed, Expr expr) {
        Set<String> out = names(needed);
        out.addAll(Exprs.columns(expr));
        return out;
    }

    private static Set<String> names(Collection<String> initial) {
        Set<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        out.addAll(initial);
        return out;
    }
}
