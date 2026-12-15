package columnar.plan.optimizer;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.Expr;
import columnar.plan.Plan;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Scans read, and projects compute, only columns used above them. */
public final class ColumnPruning implements Rule {

    @Override
    public String name() {
        return "prune";
    }

    @Override
    public Plan apply(Plan plan) {
        return prune(plan, plan.schema().names());
    }

    /** The plan, narrowed to what the parent reads plus its own needs. */
    private Plan prune(Plan plan, Collection<String> needed) {
        return switch (plan) {
            case Plan.Scan s -> {
                List<String> all = s.table().schema().names();
                List<String> keep = kept(s.columns().isEmpty() ? all : s.columns(), needed);
                yield keep.equals(all) ? new Plan.Scan(s.table(), List.of()) : new Plan.Scan(s.table(), keep);
            }
            case Plan.FileScan s -> {
                List<String> all = s.file().schema().names();
                List<String> keep = kept(s.columns().isEmpty() ? all : s.columns(), needed);
                yield keep.equals(all) ? new Plan.FileScan(s.file(), List.of()) : new Plan.FileScan(s.file(), keep);
            }
            case Plan.Filter f -> new Plan.Filter(prune(f.input(), with(needed, f.predicate())), f.predicate());
            case Plan.Project p -> project(p, needed);
            case Plan.Aggregation a -> aggregation(a, needed);
            case Plan.Sort s -> {
                Set<String> uses = names(needed);
                s.keys().stream().map(SortKey::column).forEach(uses::add);
                yield new Plan.Sort(prune(s.input(), uses), s.keys());
            }
            case Plan.Limit l -> new Plan.Limit(prune(l.input(), needed), l.count());
            case Plan.Join j -> {
                Set<String> uses = names(needed);
                uses.addAll(j.probeKeys());
                uses.addAll(j.buildKeys());
                yield new Plan.Join(prune(j.probe(), uses), prune(j.build(), uses), j.probeKeys(), j.buildKeys());
            }
        };
    }

    /** A row count still needs one column, so the first stays. */
    private static List<String> kept(List<String> columns, Collection<String> needed) {
        Set<String> wanted = names(needed);
        List<String> keep = columns.stream().filter(wanted::contains).toList();
        return keep.isEmpty() ? List.of(columns.get(0)) : keep;
    }

    private Plan project(Plan.Project p, Collection<String> needed) {
        Set<String> wanted = names(needed);
        List<String> names = new ArrayList<>();
        List<Expr> exprs = new ArrayList<>();
        Set<String> uses = names(List.of());
        for (int i = 0; i < p.names().size(); i++) {
            if (wanted.contains(p.names().get(i)) || i == p.names().size() - 1 && names.isEmpty()) {
                names.add(p.names().get(i));
                exprs.add(p.expressions().get(i));
                uses.addAll(Exprs.columns(p.expressions().get(i)));
            }
        }
        return new Plan.Project(prune(p.input(), uses), names, exprs);
    }

    /** Unread aggregates go, but one must stay. */
    private Plan aggregation(Plan.Aggregation a, Collection<String> needed) {
        Set<String> wanted = names(needed);
        List<Aggregate> keep = a.aggregates().stream().filter(x -> wanted.contains(x.name())).toList();
        if (keep.isEmpty()) {
            keep = List.of(a.aggregates().get(0));
        }
        Set<String> uses = names(a.keys());
        keep.stream().filter(x -> x.input() != null).forEach(x -> uses.addAll(Exprs.columns(x.input())));
        return new Plan.Aggregation(prune(a.input(), uses), a.keys(), keep);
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
