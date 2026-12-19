package columnar.exec.agg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LongTotalsTest {

    private static final long[] EDGES = {Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE - 1, 1, -1, 0, 1L << 62};

    /** The exact total, or null when it does not fit. */
    private static Long fits(BigInteger exact) {
        return exact.bitLength() < 64 ? exact.longValue() : null;
    }

    private static void check(BigInteger exact, LongTotals totals, int group) {
        if (fits(exact) == null) {
            assertThrows(ArithmeticException.class, () -> totals.total(group));
        } else {
            assertEquals(fits(exact), totals.total(group));
        }
    }

    @Test
    @DisplayName("any split of any values fails exactly when the true total does not fit")
    void matchesBigInteger() {
        Random random = new Random(9);
        int fitted = 0;
        for (int trial = 0; trial < 20_000; trial++) {
            int parts = 1 + random.nextInt(4);
            LongTotals[] partial = new LongTotals[parts];
            for (int p = 0; p < parts; p++) {
                partial[p] = new LongTotals(1);
                partial[p].ensure(3);
            }
            BigInteger exact = BigInteger.ZERO;
            for (int i = random.nextInt(12); i >= 0; i--) {
                long v = random.nextInt(3) == 0 ? random.nextLong() : EDGES[random.nextInt(EDGES.length)];
                partial[random.nextInt(parts)].add(2, v);
                exact = exact.add(BigInteger.valueOf(v));
            }
            for (int p = 1; p < parts; p++) {
                partial[0].merge(2, partial[p], 2);
            }
            check(exact, partial[0], 2);
            assertEquals(0, partial[0].total(1));
            fitted += fits(exact) == null ? 0 : 1;
        }
        assertEquals(true, fitted > 2_000 && fitted < 18_000, "both outcomes must occur, fitted " + fitted);
    }

    @Test
    @DisplayName("growing keeps totals and their wraps")
    void grows() {
        LongTotals totals = new LongTotals(1);
        totals.add(0, Long.MAX_VALUE);
        totals.add(0, 1);
        totals.ensure(500);
        totals.add(499, 7);
        assertThrows(ArithmeticException.class, () -> totals.total(0));
        totals.add(0, -1);
        assertEquals(Long.MAX_VALUE, totals.total(0));
        assertEquals(7, totals.total(499));
    }
}
