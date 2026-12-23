package columnar.plan.optimizer;

import columnar.expr.Expr;
import columnar.plan.Plan;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** Builds the hash table from whichever join side looks smaller. */
public final class BuildSide implements Rule {

    @Override
    public String name() {
        return "buildside";
    }

    @Override
    public Plan apply(Plan plan) {
        Plan in = Plans.map(plan, this::apply);
        // A left join must probe with its kept side.
        if (!(in instanceof Plan.Join j) || j.left()
                || Estimates.rows(j.build()) <= Estimates.rows(j.probe())) {
            return in;
        }
        List<String> names = j.schema().names();
        if (new HashSet<>(names.stream().map(n -> n.toLowerCase(Locale.ROOT)).toList()).size() < names.size()) {
            return in;
        }
        Plan swapped = new Plan.Join(j.build(), j.probe(), j.buildKeys(), j.probeKeys());
        return new Plan.Project(swapped, names, names.stream().<Expr>map(Expr::col).toList());
    }
}
