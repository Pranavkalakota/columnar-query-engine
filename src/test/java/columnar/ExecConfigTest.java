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
        assertEquals(EngineKind.ROW_BOXED, ExecConfig.rowBoxed().engine());
        assertEquals(EngineKind.ROW_TUNED, ExecConfig.rowTuned().engine());
    }

    @Test
    @DisplayName("each setter returns a new config and leaves the original alone")
    void immutable() {
        ExecConfig base = ExecConfig.vector();
        ExecConfig changed = base.batchSize(7).threads(1).engine(EngineKind.ROW_TUNED);
        assertEquals(new ExecConfig(EngineKind.ROW_TUNED, 7, 1), changed);
        assertEquals(1024, base.batchSize());
        assertEquals(EngineKind.VECTOR, base.engine());
    }

    @Test
    @DisplayName("rejects a missing engine, a non-positive batch size and a non-positive thread count")
    void validates() {
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.of(null));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().batchSize(0));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().threads(0));
    }
}
