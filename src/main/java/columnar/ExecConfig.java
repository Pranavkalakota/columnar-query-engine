package columnar;

/** How to run a plan: engine, batch size, threads, toggles. */
public record ExecConfig(EngineKind engine, int batchSize, int threads, boolean zoneMaps) {

    public static final int DEFAULT_BATCH_SIZE = 1024;

    public ExecConfig {
        if (engine == null) {
            throw new IllegalArgumentException("a config needs an engine");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        if (threads < 1) {
            throw new IllegalArgumentException("thread count must be positive: " + threads);
        }
    }

    public static ExecConfig of(EngineKind engine) {
        return new ExecConfig(engine, DEFAULT_BATCH_SIZE, 1, true);
    }

    public static ExecConfig vector() {
        return of(EngineKind.VECTOR);
    }

    public static ExecConfig rowTuned() {
        return of(EngineKind.ROW_TUNED);
    }

    public static ExecConfig rowBoxed() {
        return of(EngineKind.ROW_BOXED);
    }

    public ExecConfig batchSize(int size) {
        return new ExecConfig(engine, size, threads, zoneMaps);
    }

    public ExecConfig threads(int count) {
        return new ExecConfig(engine, batchSize, count, zoneMaps);
    }

    /** Whether file scans may skip row groups; on by default. */
    public ExecConfig zoneMaps(boolean on) {
        return new ExecConfig(engine, batchSize, threads, on);
    }

    @Override
    public String toString() {
        return engine + " batch=" + batchSize + " threads=" + threads + " zoneMaps=" + zoneMaps;
    }
}
