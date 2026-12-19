package columnar;

import columnar.plan.optimizer.Optimizer;
import java.util.Set;
import java.util.TreeSet;

/** How to run a plan: engine, batch size, threads, toggles. */
public record ExecConfig(EngineKind engine, int batchSize, int threads, int morselRows, boolean zoneMaps,
        Set<String> rulesOff) {

    public static final int DEFAULT_BATCH_SIZE = 1024;
    public static final int DEFAULT_MORSEL_ROWS = 16_384;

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
        if (morselRows < 1) {
            throw new IllegalArgumentException("morsel size must be positive: " + morselRows);
        }
        rulesOff = Set.copyOf(rulesOff);
        for (String rule : rulesOff) {
            if (!Optimizer.names().contains(rule)) {
                throw new IllegalArgumentException("no optimizer rule named " + rule + "; try " + Optimizer.names());
            }
        }
    }

    public ExecConfig(EngineKind engine, int batchSize, int threads, boolean zoneMaps) {
        this(engine, batchSize, threads, DEFAULT_MORSEL_ROWS, zoneMaps, Set.of());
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
        return new ExecConfig(engine, size, threads, morselRows, zoneMaps, rulesOff);
    }

    public ExecConfig threads(int count) {
        return new ExecConfig(engine, batchSize, count, morselRows, zoneMaps, rulesOff);
    }

    /** Table rows a worker claims at once; files use row groups. */
    public ExecConfig morselRows(int rows) {
        return new ExecConfig(engine, batchSize, threads, rows, zoneMaps, rulesOff);
    }

    /** Whether file scans may skip row groups; on by default. */
    public ExecConfig zoneMaps(boolean on) {
        return new ExecConfig(engine, batchSize, threads, morselRows, on, rulesOff);
    }

    /** Switches one optimizer rule on or off; all start on. */
    public ExecConfig rule(String name, boolean on) {
        Set<String> off = new TreeSet<>(rulesOff);
        if (on) {
            off.remove(name);
        } else {
            off.add(name);
        }
        return new ExecConfig(engine, batchSize, threads, morselRows, zoneMaps, off);
    }

    /** Exactly these rules off, the rest on. */
    public ExecConfig withRulesOff(Set<String> off) {
        return new ExecConfig(engine, batchSize, threads, morselRows, zoneMaps, off);
    }

    public ExecConfig optimizer(boolean on) {
        return withRulesOff(on ? Set.of() : Set.copyOf(Optimizer.names()));
    }

    @Override
    public String toString() {
        return engine + " batch=" + batchSize + " threads=" + threads + " zoneMaps=" + zoneMaps
                + (rulesOff.isEmpty() ? "" : " off=" + new TreeSet<>(rulesOff));
    }
}
