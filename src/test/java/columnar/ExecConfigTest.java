package columnar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.plan.optimizer.Optimizer;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ExecConfigTest {

    @Test
    @DisplayName("defaults to one thread and 1024-row batches")
    void defaults() {
        ExecConfig config = ExecConfig.vector();
        assertEquals(EngineKind.VECTOR, config.engine());
        assertEquals(1024, config.batchSize());
        assertEquals(1, config.threads());
        assertEquals(EngineKind.ROW_TUNED, ExecConfig.rowTuned().engine());
        assertEquals(EngineKind.ROW_BOXED, ExecConfig.rowBoxed().engine());
    }

    @Test
    @DisplayName("each setter returns a new config and leaves the original alone")
    void immutable() {
        ExecConfig original = ExecConfig.vector();
        ExecConfig changed = original.zoneMaps(false).batchSize(7).threads(3);
        assertTrue(original.zoneMaps());
        assertFalse(changed.zoneMaps());
        assertEquals(1024, original.batchSize());
        assertEquals(1, original.threads());
        assertEquals(7, changed.batchSize());
        assertEquals(3, changed.threads());
        assertEquals(EngineKind.VECTOR, changed.engine());
    }

    @Test
    @DisplayName("refuses a missing engine and non-positive sizes")
    void validates() {
        assertThrows(IllegalArgumentException.class, () -> new ExecConfig(null, 1024, 1, true));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().batchSize(0));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().threads(-1));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().rule("no-such-rule", false));
    }

    @Test
    @DisplayName("every optimizer rule starts on and switches off by name")
    void rules() {
        ExecConfig off = ExecConfig.vector().optimizer(false);
        assertTrue(ExecConfig.vector().rulesOff().isEmpty());
        assertEquals(Set.copyOf(Optimizer.names()), off.rulesOff());
        assertEquals(off.rulesOff(), off.batchSize(7).threads(2).zoneMaps(false).rulesOff());
        for (String name : Optimizer.names()) {
            assertEquals(Set.of(name), ExecConfig.vector().rule(name, false).rulesOff());
            assertTrue(ExecConfig.vector().rule(name, false).rule(name, true).rulesOff().isEmpty());
        }
    }
}
