package columnar.exec.vec;

import columnar.exec.agg.LongTotals;
import columnar.types.DataType;
import columnar.types.Ordering;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.Arrays;

/** COUNT, integer SUM and AVG, MIN, MAX over one column. */
final class ColumnFolders {

    private ColumnFolders() {
    }

    static GroupFolder count(int column) {
        return new Count(column);
    }

    /** A DECIMAL mean divides by unit, ten to its scale. */
    static GroupFolder integerSums(int column, DataType type, boolean mean, long unit) {
        return new IntegerSums(column, type.storage() == DataType.INT64, mean, unit);
    }

    static GroupFolder extremes(int column, DataType type, boolean max) {
        return new Extremes(column, type, max);
    }

    private static int row(int[] sel, int i) {
        return sel == null ? i : sel[i];
    }

    private static int size(int groups, int length) {
        return Math.max(groups, length * 2);
    }

    /** Counts values, skipping NULLs. */
    private static final class Count extends GroupFolder {
        private final int column;
        private long[] counts = new long[64];

        Count(int column) {
            this.column = column;
        }

        @Override
        void ensure(int groups) {
            if (groups > counts.length) {
                counts = Arrays.copyOf(counts, size(groups, counts.length));
            }
        }

        @Override
        void fold(VectorBatch batch, int[] ordinals, int rows) {
            ColumnVector v = batch.column(column);
            int[] sel = batch.selection();
            boolean nulls = v.mayHaveNulls();
            for (int i = 0; i < rows; i++) {
                if (!nulls || !v.isNull(row(sel, i))) {
                    counts[ordinals[i]]++;
                }
            }
        }

        @Override
        void merge(GroupFolder other, int[] groupOf, int count) {
            Count from = (Count) other;
            for (int i = 0; i < count; i++) {
                counts[groupOf[i]] += from.counts[i];
            }
        }

        @Override
        Object result(int group) {
            return counts[group];
        }
    }

    /** Exact long sums; overflow fails rather than wraps. */
    private static final class IntegerSums extends GroupFolder {
        private final int column;
        private final boolean wide;
        private final boolean mean;
        private final long unit;
        private final LongTotals sums = new LongTotals();
        private double[] means = new double[64];
        private long[] counts = new long[64];

        IntegerSums(int column, boolean wide, boolean mean, long unit) {
            this.column = column;
            this.wide = wide;
            this.mean = mean;
            this.unit = unit;
        }

        @Override
        void ensure(int groups) {
            sums.ensure(groups);
            if (groups > counts.length) {
                int n = size(groups, counts.length);
                means = Arrays.copyOf(means, n);
                counts = Arrays.copyOf(counts, n);
            }
        }

        @Override
        void fold(VectorBatch batch, int[] ordinals, int rows) {
            ColumnVector v = batch.column(column);
            long[] longs = wide ? ((LongVector) v).values() : null;
            int[] ints = wide ? null : ((IntVector) v).values();
            int[] sel = batch.selection();
            boolean nulls = v.mayHaveNulls();
            for (int i = 0; i < rows; i++) {
                int r = row(sel, i);
                if (nulls && v.isNull(r)) {
                    continue;
                }
                int group = ordinals[i];
                long x = wide ? longs[r] : ints[r];
                if (mean) {
                    means[group] += x;
                } else {
                    sums.add(group, x);
                }
                counts[group]++;
            }
        }

        @Override
        void merge(GroupFolder other, int[] groupOf, int count) {
            IntegerSums from = (IntegerSums) other;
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

    /** MIN or MAX in DuckDB's order; ties keep the first. */
    private static final class Extremes extends GroupFolder {
        private final int column;
        private final DataType type;
        private final boolean max;
        private long[] bestLong = new long[64];
        private double[] bestDouble = new double[64];
        private boolean[] seen = new boolean[64];

        Extremes(int column, DataType type, boolean max) {
            this.column = column;
            this.type = type;
            this.max = max;
        }

        @Override
        void ensure(int groups) {
            if (groups > seen.length) {
                int n = size(groups, seen.length);
                bestLong = Arrays.copyOf(bestLong, n);
                bestDouble = Arrays.copyOf(bestDouble, n);
                seen = Arrays.copyOf(seen, n);
            }
        }

        /** Only the field this type uses is meaningful. */
        private void offer(int group, long x, double d) {
            int comparison = type == DataType.DOUBLE ? Ordering.compareDoubles(d, bestDouble[group])
                    : Long.compare(x, bestLong[group]);
            if (!seen[group] || better(comparison)) {
                bestLong[group] = x;
                bestDouble[group] = d;
            }
            seen[group] = true;
        }

        private boolean better(int comparison) {
            return max ? comparison > 0 : comparison < 0;
        }

        @Override
        void fold(VectorBatch batch, int[] ordinals, int rows) {
            ColumnVector v = batch.column(column);
            int[] sel = batch.selection();
            boolean nulls = v.mayHaveNulls();
            double[] doubles = type == DataType.DOUBLE ? ((DoubleVector) v).values() : null;
            long[] longs = type.storage() == DataType.INT64 ? ((LongVector) v).values() : null;
            int[] ints = doubles == null && longs == null ? ((IntVector) v).values() : null;
            for (int i = 0; i < rows; i++) {
                int r = row(sel, i);
                if (nulls && v.isNull(r)) {
                    continue;
                }
                int group = ordinals[i];
                if (doubles != null) {
                    double x = doubles[r];
                    if (!seen[group] || better(Ordering.compareDoubles(x, bestDouble[group]))) {
                        bestDouble[group] = x;
                    }
                } else {
                    long x = longs != null ? longs[r] : ints[r];
                    if (!seen[group] || better(Long.compare(x, bestLong[group]))) {
                        bestLong[group] = x;
                    }
                }
                seen[group] = true;
            }
        }

        @Override
        void merge(GroupFolder other, int[] groupOf, int count) {
            Extremes from = (Extremes) other;
            for (int i = 0; i < count; i++) {
                if (from.seen[i]) {
                    offer(groupOf[i], from.bestLong[i], from.bestDouble[i]);
                }
            }
        }

        @Override
        Object result(int group) {
            if (!seen[group]) {
                return null;
            }
            return switch (type) {
                case DOUBLE -> bestDouble[group];
                case INT64, DECIMAL -> bestLong[group];
                default -> (int) bestLong[group];
            };
        }
    }
}
