package columnar.exec.parallel;

import columnar.exec.vec.PartialAggregate;
import columnar.exec.vec.VectorOperator;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.List;
import java.util.function.Function;

/** One private aggregate per worker, merged once all are done. */
public final class ParallelAggregate<T extends PartialAggregate<T>> implements VectorOperator {

    private final Pipeline pipeline;
    private final Function<VectorOperator, T> aggregate;
    private final int threads;
    private final Schema schema;
    private T merged;

    public ParallelAggregate(Pipeline pipeline, Function<VectorOperator, T> aggregate, int threads) {
        this.pipeline = pipeline;
        this.aggregate = aggregate;
        this.threads = threads;
        this.schema = aggregate.apply(pipeline.prototype()).schema();
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        merged = null;
    }

    @Override
    public VectorBatch next() {
        if (merged == null) {
            List<T> parts = pipeline.run(threads, (input, cursor) -> {
                T part = aggregate.apply(input);
                part.open();
                part.accumulate(cursor::current);
                return part;
            });
            merged = parts.get(0);
            merged.merge(parts.subList(1, parts.size()));
        }
        return merged.next();
    }

    @Override
    public void close() {
        merged = null;
    }

    @Override
    public String toString() {
        return "ParallelAggregate(" + threads + " threads)";
    }
}
