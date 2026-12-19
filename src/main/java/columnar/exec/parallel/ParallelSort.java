package columnar.exec.parallel;

import columnar.exec.sort.IntHeap;
import columnar.exec.sort.SortKey;
import columnar.exec.vec.BatchOrder;
import columnar.exec.vec.VectorOperator;
import columnar.storage.Rechunk;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/** Each worker sorts its own rows; the runs are merged on demand. */
public final class ParallelSort implements VectorOperator {

    private final Pipeline pipeline;
    private final BiFunction<VectorOperator, List<SortKey>, VectorOperator> sorter;
    private final List<SortKey> keys;
    private final int batchSize;
    private final int threads;
    private final Schema schema;
    private final BatchOrder order;
    private List<Run> runs;
    /** Runs with rows left, the one to emit next on top. */
    private int[] heap;
    private int live;

    /** The sorter is a full sort or a TopN, over the keys it is given. */
    public ParallelSort(Pipeline pipeline, BiFunction<VectorOperator, List<SortKey>, VectorOperator> sorter,
            List<SortKey> keys, int batchSize, int threads) {
        this.pipeline = pipeline;
        this.sorter = sorter;
        this.keys = PositionColumn.total(keys);
        this.batchSize = batchSize;
        this.threads = threads;
        this.schema = pipeline.schema();
        this.order = new BatchOrder(new PositionColumn(pipeline.prototype(), null).schema(), this.keys);
    }

    /** One worker's sorted batches and the next unread row. */
    private static final class Run {
        final List<VectorBatch> batches = new ArrayList<>();
        int batch;
        int row;

        VectorBatch current() {
            return batches.get(batch);
        }

        /** Moves on n rows within the batch; false at the end. */
        boolean advance(int n) {
            row += n;
            if (row == current().rowCount()) {
                batches.set(batch++, null);
                row = 0;
            }
            return batch < batches.size();
        }
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        runs = null;
    }

    @Override
    public VectorBatch next() {
        if (runs == null) {
            sortRuns();
        }
        if (live == 0) {
            return null;
        }
        VectorBatch out = VectorBatch.allocate(schema, batchSize);
        int filled = 0;
        while (filled < batchSize && live > 0) {
            Run run = runs.get(heap[0]);
            int n = leading(run, batchSize - filled);
            for (int c = 0; c < schema.size(); c++) {
                Rechunk.copy(run.current().column(c), run.row, out.column(c), filled, n);
            }
            filled += n;
            int top = run.advance(n) ? heap[0] : heap[--live];
            if (live > 0) {
                IntHeap.replaceTop(heap, live, top, this::sooner);
            }
        }
        out.setRowCount(filled);
        return out;
    }

    private void sortRuns() {
        runs = pipeline.run(threads, (input, cursor) -> {
            Run run = new Run();
            VectorOperator sorted = sorter.apply(new PositionColumn(input, cursor), keys);
            sorted.open();
            VectorBatch batch;
            while ((batch = sorted.next()) != null) {
                run.batches.add(batch);
            }
            return run;
        });
        heap = new int[runs.size()];
        live = 0;
        for (int r = 0; r < runs.size(); r++) {
            if (!runs.get(r).batches.isEmpty()) {
                heap[live++] = r;
            }
        }
        IntHeap.heapify(heap, live, this::sooner);
    }

    /** Rows of the top run, in this batch, before any other run's. */
    private int leading(Run top, int limit) {
        int most = Math.min(limit, top.current().rowCount() - top.row);
        if (live == 1) {
            return most;
        }
        Run rival = runs.get(live > 2 && sooner(heap[2], heap[1]) > 0 ? heap[2] : heap[1]);
        int n = 1;
        while (n < most && order.compare(top.current(), top.row + n, rival.current(), rival.row) < 0) {
            n++;
        }
        return n;
    }

    /** Positive when run a's next row sorts before run b's. */
    private int sooner(int a, int b) {
        Run x = runs.get(a);
        Run y = runs.get(b);
        return order.compare(y.current(), y.row, x.current(), x.row);
    }

    @Override
    public void close() {
        runs = null;
    }

    @Override
    public String toString() {
        return "ParallelSort" + keys;
    }
}
