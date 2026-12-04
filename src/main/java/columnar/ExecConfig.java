package columnar;

public record ExecConfig(EngineKind engine, int batchSize, int threads) {

    public static final int DEFAULT_BATCH_SIZE = 1024;

    public ExecConfig {
        if (engine == null) {
            throw new IllegalArgumentException("an execution config needs an engine");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        if (threads < 1) {
            throw new IllegalArgumentException("thread count must be positive: " + threads);
        }
    }

    public static ExecConfig of(EngineKind engine) {
        return new ExecConfig(engine, DEFAULT_BATCH_SIZE, 1);
    }

    public static ExecConfig rowBoxed() {
        return of(EngineKind.ROW_BOXED);
    }

    public static ExecConfig rowTuned() {
        return of(EngineKind.ROW_TUNED);
    }

    public static ExecConfig vector() {
        return of(EngineKind.VECTOR);
    }

    public ExecConfig engine(EngineKind engine) {
        return new ExecConfig(engine, batchSize, threads);
    }

    public ExecConfig batchSize(int batchSize) {
        return new ExecConfig(engine, batchSize, threads);
    }

    public ExecConfig threads(int threads) {
        return new ExecConfig(engine, batchSize, threads);
    }

    @Override
    public String toString() {
        return engine + " batch=" + batchSize + " threads=" + threads;
    }
}
