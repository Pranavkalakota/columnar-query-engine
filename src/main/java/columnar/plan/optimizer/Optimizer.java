package columnar.plan.optimizer;

import columnar.plan.Plan;
import java.util.List;
import java.util.Set;

/** Runs every enabled rule, in a fixed order. */
public final class Optimizer {

    private static final List<Rule> RULES = List.of(new ConstantFolding(), new PredicatePushdown(),
            new BuildSide(), new ColumnPruning(), new LateMaterialization());

    private Optimizer() {
    }

    public static List<String> names() {
        return RULES.stream().map(Rule::name).toList();
    }

    public static Plan optimize(Plan plan, Set<String> off) {
        plan = DecimalAlignment.apply(plan);
        for (Rule rule : RULES) {
            if (!off.contains(rule.name())) {
                plan = rule.apply(plan);
                plan.schema();
            }
        }
        return plan;
    }
}
