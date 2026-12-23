package columnar.exec.vec;

import columnar.exec.agg.Aggregate;
import columnar.exec.agg.AggregateFunction;
import columnar.exec.agg.LongTotals;
import columnar.expr.Expr;
import columnar.expr.vec.DoubleCompiler;
import columnar.expr.vec.DoubleKernel;
import columnar.expr.vec.LongCompiler;
import columnar.expr.vec.LongKernel;
import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.Arrays;

/** One aggregate's running state, one entry per group. */
abstract class GroupFolder {

    /** Makes room for every group seen so far. */
    abstract void ensure(int groups);

    abstract void fold(VectorBatch batch, int[] ordinals, int rows);

    /** Adds another folder's first count groups; groupOf maps them here. */
    abstract void merge(GroupFolder other, int[] groupOf, int count);

    /** The aggregate for a group, or null when nothing contributed. */
    abstract Object result(int group);

    /** A kernel folder, or else the row-by-row one. */
    static GroupFolder forAggregate(Aggregate aggregate, Schema input) {
        try {
            return kernelFor(aggregate, input);
        } catch (UnsupportedOperationException noKernel) {
            return new RowFolder(aggregate, input);
        }
    }

    /** The kernel folder for an aggregate, or a clear refusal. */
    static GroupFolder kernelFor(Aggregate aggregate, Schema input) {
        AggregateFunction function = aggregate.function();
        if (function == AggregateFunction.COUNT_STAR) {
            return counter();
        }
        Expr expr = aggregate.input();
        DataType type = expr.type(input);
        return switch (function) {
            case COUNT -> ColumnFolders.count(column(expr, input));
            case MIN, MAX -> {
                if (type == DataType.VARCHAR || type == DataType.BOOLEAN) {
                    throw new UnsupportedOperationException("no kernel for " + function + " over " + type);
                }
                yield ColumnFolders.extremes(column(expr, input), type, function == AggregateFunction.MAX);
            }
            default -> {
                boolean mean = function == AggregateFunction.AVG;
                if (type == DataType.DOUBLE) {
                    yield sums(DoubleCompiler.compile(expr, input), mean);
                }
                if (type != DataType.INT32 && type != DataType.INT64 && type != DataType.DECIMAL) {
                    throw new UnsupportedOperationException("no kernel for " + function + " over " + type);
                }
                long unit = type == DataType.DECIMAL ? Decimals.power(expr.scale(input)) : 1;
                yield expr instanceof Expr.ColumnRef
                        ? ColumnFolders.integerSums(column(expr, input), type, mean, unit)
                        : new LongSums(LongCompiler.compile(expr, input), mean, unit);
            }
        };
    }

    private static int column(Expr expr, Schema input) {
        if (!(expr instanceof Expr.ColumnRef ref)) {
            throw new UnsupportedOperationException("needs a plain column: " + expr);
        }
        return input.requireIndexOf(ref.name());
    }

    static GroupFolder counter() {
        return new Counter();
    }

    /** SUM or AVG over any compiled double expression. */
    static GroupFolder sums(DoubleKernel kernel, boolean mean) {
        return new Sums(kernel, mean);
    }

    private static final class Counter extends GroupFolder {
        private long[] counts = new long[64];

        @Override
        void ensure(int groups) {
            if (groups > counts.length) {
                counts = Arrays.copyOf(counts, Math.max(groups, counts.length * 2));
            }
        }

        @Override
        void fold(VectorBatch batch, int[] ordinals, int rows) {
            for (int i = 0; i < rows; i++) {
                counts[ordinals[i]]++;
            }
        }

        @Override
        void merge(GroupFolder other, int[] groupOf, int count) {
            Counter from = (Counter) other;
            for (int i = 0; i < count; i++) {
                counts[groupOf[i]] += from.counts[i];
            }
        }

        @Override
        Object result(int group) {
            return counts[group];
        }
    }

    private static final class Sums extends GroupFolder {
        private final DoubleKernel kernel;
        private final boolean mean;
        private double[] sums = new double[64];
        private long[] counts = new long[64];
        private double[] values = new double[0];
        private boolean[] valid = new boolean[0];

        Sums(DoubleKernel kernel, boolean mean) {
            this.kernel = kernel;
            this.mean = mean;
        }

        @Override
        void ensure(int groups) {
            if (groups > sums.length) {
                int size = Math.max(groups, sums.length * 2);
                sums = Arrays.copyOf(sums, size);
                counts = Arrays.copyOf(counts, size);
            }
        }

        @Override
        void fold(VectorBatch batch, int[] ordinals, int rows) {
            if (values.length < rows) {
                values = new double[rows];
                valid = new boolean[rows];
            }
            boolean all = kernel.evaluate(batch, batch.selection(), rows, values, valid);
            for (int i = 0; i < rows; i++) {
                if (all || valid[i]) {
                    int group = ordinals[i];
                    sums[group] += values[i];
                    counts[group]++;
                }
            }
        }

        @Override
        void merge(GroupFolder other, int[] groupOf, int count) {
            Sums from = (Sums) other;
            for (int i = 0; i < count; i++) {
                sums[groupOf[i]] += from.sums[i];
                counts[groupOf[i]] += from.counts[i];
            }
        }

        @Override
        Object result(int group) {
            if (counts[group] == 0) {
                return null;
            }
            return mean ? sums[group] / counts[group] : sums[group];
        }
    }

    /** Exact integer sums over a compiled expression. */
    private static final class LongSums extends GroupFolder {
        private final LongKernel kernel;
        private final boolean mean;
        private final long unit;
        private final LongTotals sums = new LongTotals();
        private double[] means = new double[64];
        private long[] counts = new long[64];
        private long[] values = new long[0];
        private boolean[] valid = new boolean[0];

        LongSums(LongKernel kernel, boolean mean, long unit) {
            this.kernel = kernel;
            this.mean = mean;
            this.unit = unit;
        }

        @Override
        void ensure(int groups) {
            sums.ensure(groups);
            if (groups > counts.length) {
                int size = Math.max(groups, counts.length * 2);
                means = Arrays.copyOf(means, size);
                counts = Arrays.copyOf(counts, size);
            }
        }

        @Override
        void fold(VectorBatch batch, int[] ordinals, int rows) {
            if (values.length < rows) {
                values = new long[rows];
                valid = new boolean[rows];
            }
            boolean all = kernel.evaluate(batch, batch.selection(), rows, values, valid);
            for (int i = 0; i < rows; i++) {
                if (all || valid[i]) {
                    int group = ordinals[i];
                    if (mean) {
                        means[group] += values[i];
                    } else {
                        sums.add(group, values[i]);
                    }
                    counts[group]++;
                }
            }
        }

        @Override
        void merge(GroupFolder other, int[] groupOf, int count) {
            LongSums from = (LongSums) other;
            for (int i = 0; i < count; i++) {
                sums.merge(groupOf[i], from.sums, i);
                means[groupOf[i]] += from.means[i];
                counts[groupOf[i]] += from.counts[i];
            }
        }

        @Override
        Object result(int group) {
            if (counts[group] == 0) {
                return null;
            }
            return mean ? (Object) (means[group] / counts[group] / unit) : (Object) sums.total(group);
        }
    }
}
