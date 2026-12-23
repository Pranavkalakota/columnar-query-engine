package columnar.expr.vec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.expr.BinaryOp;
import columnar.vector.Validity;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SimdCompareTest {

    private static final BinaryOp[] OPS = {BinaryOp.LESS, BinaryOp.LESS_OR_EQUAL, BinaryOp.GREATER,
        BinaryOp.GREATER_OR_EQUAL};
    private static final double[] ODD = {Double.NaN, -0.0, 0.0, Double.NEGATIVE_INFINITY,
        Double.POSITIVE_INFINITY, Double.MIN_VALUE, -Double.MAX_VALUE};
    private static final long[] EDGES = {Long.MIN_VALUE, Long.MIN_VALUE + 1, -1, 0, 1, Long.MAX_VALUE - 1,
        Long.MAX_VALUE};

    private static Validity nulls(Random random, int n) {
        Validity v = Validity.allValid(n);
        if (random.nextBoolean()) {
            for (int i = 0; i < n; i++) {
                if (random.nextInt(4) == 0) {
                    v.setNull(i);
                }
            }
        }
        return v;
    }

    private static int[] rows(int[] out, int k) {
        return Arrays.copyOf(out, k);
    }

    @Test
    @DisplayName("the test JVM loads the Vector API, so the SIMD path is the one tested")
    void simdIsOn() {
        assertTrue(Simd.ON);
    }

    @Test
    @DisplayName("SIMD int and double filters keep exactly the scalar loops' rows")
    void matchesScalar() {
        Random random = new Random(41L);
        for (int round = 0; round < 3000; round++) {
            int n = random.nextInt(70);
            Validity nulls = nulls(random, n);
            int[] ints = new int[n];
            double[] doubles = new double[n];
            for (int i = 0; i < n; i++) {
                ints[i] = random.nextInt(8) == 0 ? (random.nextBoolean() ? Integer.MIN_VALUE : Integer.MAX_VALUE)
                        : random.nextInt(20) - 10;
                doubles[i] = random.nextInt(6) == 0 ? ODD[random.nextInt(ODD.length)] : random.nextInt(20) - 10;
            }
            int ic = random.nextInt(24) - 12;
            double dc = random.nextInt(5) == 0 ? ODD[1 + random.nextInt(ODD.length - 1)] : random.nextInt(24) - 12;
            for (BinaryOp op : OPS) {
                int[] a = new int[n];
                int[] b = new int[n];
                int expected = switch (op) {
                    case LESS -> IntCompare.lt(ints, ic, nulls, n, a);
                    case LESS_OR_EQUAL -> IntCompare.le(ints, ic, nulls, n, a);
                    case GREATER -> IntCompare.gt(ints, ic, nulls, n, a);
                    default -> IntCompare.ge(ints, ic, nulls, n, a);
                };
                assertArrayEquals(rows(a, expected), rows(b, SimdCompare.ints(ints, op, ic, nulls, n, b)),
                        "int " + op + " " + ic + " over " + Arrays.toString(ints));
                expected = switch (op) {
                    case LESS -> DoubleCompare.lt(doubles, dc, nulls, n, a);
                    case LESS_OR_EQUAL -> DoubleCompare.le(doubles, dc, nulls, n, a);
                    case GREATER -> DoubleCompare.gt(doubles, dc, nulls, n, a);
                    default -> DoubleCompare.ge(doubles, dc, nulls, n, a);
                };
                assertArrayEquals(rows(a, expected), rows(b, SimdCompare.doubles(doubles, op, dc, nulls, n, b)),
                        "double " + op + " " + dc + " over " + Arrays.toString(doubles));
            }
        }
    }

    @Test
    @DisplayName("the SIMD long range matches a plain loop, at the edges of the range too")
    void longRangeMatches() {
        Random random = new Random(43L);
        for (int round = 0; round < 3000; round++) {
            int n = random.nextInt(70);
            Validity nulls = nulls(random, n);
            long[] v = new long[n];
            for (int i = 0; i < n; i++) {
                v[i] = random.nextInt(5) == 0 ? EDGES[random.nextInt(EDGES.length)] : random.nextInt(20) - 10;
            }
            long lo = random.nextInt(4) == 0 ? EDGES[random.nextInt(EDGES.length)] : random.nextInt(20) - 10;
            long hi = random.nextBoolean() ? lo : random.nextInt(4) == 0 || lo > Long.MAX_VALUE - 8 ? Long.MAX_VALUE
                    : lo + random.nextInt(8);
            boolean outside = random.nextBoolean();
            int[] expected = new int[n];
            int k = 0;
            for (int i = 0; i < n; i++) {
                boolean in = v[i] >= lo && v[i] <= hi;
                if (in != outside && nulls.isValid(i)) {
                    expected[k++] = i;
                }
            }
            int[] out = new int[n];
            int got = SimdCompare.longRange(v, lo, hi - lo, outside, nulls, n, out);
            assertArrayEquals(rows(expected, k), rows(out, got), lo + ".." + hi + " " + outside + " " + Arrays.toString(v));
        }
    }
}
