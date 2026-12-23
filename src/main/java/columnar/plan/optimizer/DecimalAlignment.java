package columnar.plan.optimizer;

import columnar.exec.agg.Aggregate;
import columnar.expr.DecimalScales;
import columnar.plan.Plan;

/** Always runs first: scales decide meaning, not speed. */
final class DecimalAlignment {

    private DecimalAlignment() {
    }

    static Plan apply(Plan plan) {
        Plan in = Plans.map(plan, DecimalAlignment::apply);
        return switch (in) {
            case Plan.Filter f -> new Plan.Filter(f.input(), DecimalScales.align(f.predicate(), f.input().schema()));
            case Plan.Project p -> new Plan.Project(p.input(), p.names(), p.expressions().stream()
                    .map(e -> DecimalScales.align(e, p.input().schema())).toList());
            case Plan.Aggregation a -> new Plan.Aggregation(a.input(), a.keys(), a.aggregates().stream()
                    .map(x -> x.input() == null ? x : new Aggregate(x.function(),
                            DecimalScales.align(x.input(), a.input().schema()), x.name()))
                    .toList());
            default -> in;
        };
    }
}
