package columnar.exec.parallel;

import columnar.exec.vec.VectorGather;
import columnar.exec.vec.VectorOperator;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Collects a pipeline's rows, in the order one thread gives. */
public final class ParallelGather implements VectorOperator {

    private final Pipeline pipeline;
    private final int threads;
    private final Schema schema;
    private List<VectorBatch> rows;
    private int emitted;

    public ParallelGather(Pipeline pipeline, int threads) {
        this.pipeline = pipeline;
        this.threads = threads;
        this.schema = pipeline.schema();
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        rows = null;
        emitted = 0;
    }

    /** Runs the whole pipeline on the first call. */
    @Override
    public VectorBatch next() {
        if (rows == null) {
            rows = collect();
        }
        return emitted < rows.size() ? rows.set(emitted++, null) : null;
    }

    private List<VectorBatch> collect() {
        List<List<VectorBatch>> byMorsel = new ArrayList<>(Collections.nCopies(pipeline.morsels(), null));
        pipeline.run(threads, (input, cursor) -> {
            input.open();
            VectorBatch batch;
            int last = -1;
            List<VectorBatch> out = null;
            while ((batch = input.next()) != null) {
                if (cursor.current() != last) {
                    last = cursor.current();
                    out = new ArrayList<>();
                    byMorsel.set(last, out);
                }
                out.add(VectorGather.compact(batch));
            }
            return null;
        });
        List<VectorBatch> all = new ArrayList<>();
        for (List<VectorBatch> morsel : byMorsel) {
            if (morsel != null) {
                all.addAll(morsel);
            }
        }
        return all;
    }

    @Override
    public void close() {
        rows = null;
    }

    @Override
    public String toString() {
        return "ParallelGather(" + threads + " threads)";
    }
}
