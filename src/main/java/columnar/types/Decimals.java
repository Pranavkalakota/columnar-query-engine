package columnar.types;

import java.math.BigDecimal;

/** Scaled-long arithmetic; every overflow throws rather than wraps. */
public final class Decimals {

    /** A long holds 18 digits, so scales stop there. */
    public static final int MAX_SCALE = 18;

    private static final long[] POWERS = new long[MAX_SCALE + 1];

    static {
        POWERS[0] = 1;
        for (int i = 1; i <= MAX_SCALE; i++) {
            POWERS[i] = POWERS[i - 1] * 10;
        }
    }

    private Decimals() {
    }

    public static long power(int scale) {
        return POWERS[scale];
    }

    /** Raises a value's scale; lowering would round. */
    public static long rescale(long unscaled, int from, int to) {
        if (to < from) {
            throw new IllegalArgumentException("cannot lower scale " + from + " to " + to);
        }
        return to == from ? unscaled : Math.multiplyExact(unscaled, POWERS[to - from]);
    }

    public static double toDouble(long unscaled, int scale) {
        return unscaled / (double) POWERS[scale];
    }

    public static BigDecimal toBigDecimal(long unscaled, int scale) {
        return BigDecimal.valueOf(unscaled, scale);
    }

    /** Exact, or throws: a literal must not round silently. */
    public static long unscaled(BigDecimal value, int scale) {
        return value.setScale(scale).unscaledValue().longValueExact();
    }
}
