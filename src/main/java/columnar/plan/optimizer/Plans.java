package columnar.plan.optimizer;

import columnar.plan.Plan;
import java.util.List;
import java.util.function.UnaryOperator;

/** Child access for plan nodes, so rules can recurse generically. */
final class Plans {

    private Plans() {
    }

    static List<Plan> inputs(Plan plan) {
        return switch (plan) {
            case Plan.Scan s -> List.of();
            case Plan.FileScan s -> List.of();
            case Plan.Filter f -> List.of(f.input());
            case Plan.Project p -> List.of(p.input());
            case Plan.Aggregation a -> List.of(a.input());
            case Plan.Sort s -> List.of(s.input());
            case Plan.Limit l -> List.of(l.input());
            case Plan.Join j -> List.of(j.probe(), j.build());
        };
    }

    /** The same node over rewritten inputs. */
    static Plan map(Plan plan, UnaryOperator<Plan> f) {
        return switch (plan) {
            case Plan.Scan s -> s;
            case Plan.FileScan s -> s;
            case Plan.Filter x -> new Plan.Filter(f.apply(x.input()), x.predicate());
            case Plan.Project x -> new Plan.Project(f.apply(x.input()), x.names(), x.expressions());
            case Plan.Aggregation x -> new Plan.Aggregation(f.apply(x.input()), x.keys(), x.aggregates());
            case Plan.Sort x -> new Plan.Sort(f.apply(x.input()), x.keys());
            case Plan.Limit x -> new Plan.Limit(f.apply(x.input()), x.count());
            case Plan.Join x -> new Plan.Join(f.apply(x.probe()), f.apply(x.build()), x.probeKeys(), x.buildKeys());
        };
    }
}
