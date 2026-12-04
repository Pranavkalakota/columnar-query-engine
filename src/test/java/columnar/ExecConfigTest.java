package columnar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
        ExecConfig changed = original.batchSize(7).threads(3);
        assertEquals(1024, original.batchSize());
        assertEquals(1, original.threads());
        assertEquals(7, changed.batchSize());
        assertEquals(3, changed.threads());
        assertEquals(EngineKind.VECTOR, changed.engine());
    }

    @Test
    @DisplayName("refuses a missing engine and non-positive sizes")
    void validates() {
        assertThrows(IllegalArgumentException.class, () -> new ExecConfig(null, 1024, 1));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().batchSize(0));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().threads(-1));
    }
}
