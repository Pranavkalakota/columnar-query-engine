package columnar.exec.agg;

import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Schema;
import columnar.types.Ordering;

/** Folds one aggregate's running state. */
public sealed interface Accumulator {

    void accept(Object value);

    /** The aggregate so far, or null when nothing contributed. */
    Object result();

    /** Folds in another accumulator of the same kind. */
    void merge(Accumulator other);

    /** A DECIMAL average divides out the input's scale. */
    static Accumulator create(Aggregate aggregate, Schema input) {
        Accumulator out = create(aggregate.function(), aggregate.resultType(input));
        boolean decimal = aggregate.input() != null && aggregate.input().type(input) == DataType.DECIMAL;
        if (out instanceof Average average && decimal) {
            average.unit = Decimals.power(aggregate.input().scale(input));
        }
        return out;
    }

    static Accumulator create(AggregateFunction function, DataType resultType) {
        return switch (function) {
            case COUNT_STAR -> new CountRows();
            case COUNT -> new CountValues();
            case SUM -> resultType == DataType.DOUBLE ? new DoubleSum() : new LongSum();
            case AVG -> new Average();
            case MIN -> new Extreme(false);
            case MAX -> new Extreme(true);
        };
    }

    /** Counts every row. */
    final class CountRows implements Accumulator {
        private long count;

        @Override
        public void accept(Object ignored) {
            count++;
        }

        @Override
        public void merge(Accumulator other) {
            count += ((CountRows) other).count;
        }

        @Override
        public Object result() {
            return count;
        }
    }

    final class CountValues implements Accumulator {
        private long count;

        @Override
        public void accept(Object value) {
            if (value != null) {
                count++;
            }
        }

        @Override
        public void merge(Accumulator other) {
            count += ((CountValues) other).count;
        }

        @Override
        public Object result() {
            return count;
        }
    }

    final class LongSum implements Accumulator {
        private final LongTotals sum = new LongTotals(1);
        private boolean any;

        @Override
        public void accept(Object value) {
            if (value != null) {
                sum.add(0, ((Number) value).longValue());
                any = true;
            }
        }

        @Override
        public void merge(Accumulator other) {
            sum.merge(0, ((LongSum) other).sum, 0);
            any |= ((LongSum) other).any;
        }

        @Override
        public Object result() {
            return any ? sum.total(0) : null;
        }
    }

    final class DoubleSum implements Accumulator {
        private double sum;
        private boolean any;

        @Override
        public void accept(Object value) {
            if (value != null) {
                sum += ((Number) value).doubleValue();
                any = true;
            }
        }

        @Override
        public void merge(Accumulator other) {
            sum += ((DoubleSum) other).sum;
            any |= ((DoubleSum) other).any;
        }

        @Override
        public Object result() {
            return any ? sum : null;
        }
    }

    final class Average implements Accumulator {
        private double sum;
        private long count;
        private long unit = 1;

        @Override
        public void accept(Object value) {
            if (value != null) {
                sum += ((Number) value).doubleValue();
                count++;
            }
        }

        @Override
        public void merge(Accumulator other) {
            sum += ((Average) other).sum;
            count += ((Average) other).count;
        }

        @Override
        public Object result() {
            return count == 0 ? null : sum / count / unit;
        }
    }

    /** MIN and MAX over one column. */
    final class Extreme implements Accumulator {
        private final boolean max;
        private Comparable<Object> best;

        Extreme(boolean max) {
            this.max = max;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void accept(Object value) {
            if (value == null) {
                return;
            }
            Comparable<Object> candidate = (Comparable<Object>) value;
            int c = best == null ? 0 : compare(candidate, best);
            if (best == null || (max ? c > 0 : c < 0)) {
                best = candidate;
            }
        }

        /** NaN greatest, -0.0 equal to 0.0, strings by code point. */
        private static int compare(Object a, Object b) {
            if (a instanceof Double x && b instanceof Double y) {
                return Ordering.compareDoubles(x, y);
            }
            if (a instanceof String x && b instanceof String y) {
                return Ordering.compareStrings(x, y);
            }
            @SuppressWarnings("unchecked")
            Comparable<Object> comparable = (Comparable<Object>) a;
            return comparable.compareTo(b);
        }

        @Override
        public void merge(Accumulator other) {
            accept(other.result());
        }

        @Override
        public Object result() {
            return best;
        }
    }
}
