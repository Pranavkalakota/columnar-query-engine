package columnar.exec.agg;

import java.util.Arrays;

/** Exact long sums per group; only the final total can overflow. */
public final class LongTotals {

    private long[] sums;
    /** Times each sum wrapped past 64 bits; null until one does. */
    private int[] wraps;

    public LongTotals() {
        this(64);
    }

    public LongTotals(int groups) {
        sums = new long[groups];
    }

    public void ensure(int groups) {
        if (groups > sums.length) {
            int size = Math.max(groups, sums.length * 2);
            sums = Arrays.copyOf(sums, size);
            wraps = wraps == null ? null : Arrays.copyOf(wraps, size);
        }
    }

    public void add(int group, long value) {
        long old = sums[group];
        long sum = old + value;
        sums[group] = sum;
        if (((old ^ sum) & (value ^ sum)) < 0) {
            wrap(group, value < 0 ? -1 : 1);
        }
    }

    /** Adds another table's total for one of its groups. */
    public void merge(int group, LongTotals other, int from) {
        add(group, other.sums[from]);
        if (other.wraps != null && other.wraps[from] != 0) {
            wrap(group, other.wraps[from]);
        }
    }

    private void wrap(int group, int by) {
        if (wraps == null) {
            wraps = new int[sums.length];
        }
        wraps[group] += by;
    }

    /** The total, or a failure when it does not fit. */
    public long total(int group) {
        if (wraps != null && wraps[group] != 0) {
            throw new ArithmeticException("long overflow");
        }
        return sums[group];
    }
}
