package columnar.plan.optimizer;

import columnar.plan.Plan;

/** One rewrite that never changes a plan's results. */
public interface Rule {

    /** The name that switches this rule off. */
    String name();

    Plan apply(Plan plan);
}
