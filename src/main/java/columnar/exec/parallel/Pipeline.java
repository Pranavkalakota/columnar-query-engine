package columnar.exec.parallel;

import columnar.exec.vec.JoinTable;
import columnar.exec.vec.VectorFileScan;
import columnar.exec.vec.VectorHashJoin;
import columnar.exec.vec.VectorOperator;
import columnar.expr.Expr;
import columnar.storage.InMemoryTable;
import columnar.storage.RowGroupFile;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** A scan and the streaming operators above it, copied per worker. */
public final class Pipeline {

    private final int morsels;
    private final Function<MorselQueue.Cursor, VectorOperator> source;
    private final List<UnaryOperator<VectorOperator>> stages = new ArrayList<>();
    private final List<Runnable> preparations = new ArrayList<>();

    private Pipeline(int morsels, Function<MorselQueue.Cursor, VectorOperator> source) {
        this.morsels = morsels;
        this.source = source;
    }

    public static Pipeline over(InMemoryTable table, int morselRows) {
        return new Pipeline(TableMorselScan.morsels(table, morselRows),
                cursor -> new TableMorselScan(table, morselRows, cursor));
    }

    /** One morsel per row group; prune may be null. */
    public static Pipeline over(RowGroupFile file, List<String> columns, Expr prune, int size) {
        return new Pipeline(file.rowGroupCount(),
                cursor -> new VectorFileScan(file, columns, prune, size, cursor::advance));
    }

    /** Adds an operator; each worker builds its own. */
    public Pipeline then(UnaryOperator<VectorOperator> stage) {
        stages.add(stage);
        return this;
    }

    /** Adds a join, built once up front and probed by every worker. */
    public Pipeline join(VectorOperator build, List<String> probeKeys, List<String> buildKeys, int size) {
        JoinTable table = new JoinTable(build.schema(), buildKeys);
        preparations.add(() -> {
            try (build) {
                build.open();
                table.build(build);
            }
        });
        return then(probe -> new VectorHashJoin(probe, table, probeKeys, size));
    }

    /** An operator tree nobody runs, for its schema and checks. */
    public VectorOperator prototype() {
        return worker(new MorselQueue(0).cursor());
    }

    public Schema schema() {
        return prototype().schema();
    }

    private VectorOperator worker(MorselQueue.Cursor cursor) {
        VectorOperator op = source.apply(cursor);
        for (UnaryOperator<VectorOperator> stage : stages) {
            op = stage.apply(op);
        }
        return op;
    }

    int morsels() {
        return morsels;
    }

    /** Runs body on every worker and returns what each produced. */
    <T> List<T> run(int threads, BiFunction<VectorOperator, MorselQueue.Cursor, T> body) {
        preparations.forEach(Runnable::run);
        int workers = Math.max(1, Math.min(threads, morsels));
        MorselQueue queue = new MorselQueue(morsels);
        @SuppressWarnings("unchecked")
        T[] results = (T[]) new Object[workers];
        WorkerPool.run(workers, queue, w -> {
            MorselQueue.Cursor cursor = queue.cursor();
            try (VectorOperator op = worker(cursor)) {
                op.open();
                results[w] = body.apply(op, cursor);
            }
        });
        return Arrays.asList(results);
    }
}
