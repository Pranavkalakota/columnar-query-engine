package columnar.differential;

import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.plan.optimizer.Optimizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Small and default batches, then all rules off and each rule off. */
final class OptimizerVariants {

    private OptimizerVariants() {
    }

    static List<ExecConfig> of(EngineKind kind) {
        ExecConfig base = ExecConfig.of(kind);
        List<ExecConfig> out = new ArrayList<>(List.of(base.batchSize(7), base, base.optimizer(false)));
        Optimizer.names().forEach(rule -> out.add(base.withRulesOff(Set.of(rule))));
        return out;
    }
}
