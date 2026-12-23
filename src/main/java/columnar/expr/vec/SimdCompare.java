package columnar.expr.vec;

import columnar.expr.BinaryOp;
import columnar.vector.Validity;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/** Dense SIMD filters; a table turns lane masks into rows. */
final class SimdCompare {

    private static final VectorSpecies<Integer> INTS = IntVector.SPECIES_PREFERRED;
    private static final VectorSpecies<Double> DOUBLES = DoubleVector.SPECIES_PREFERRED;
    private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;
    private static final int INT_LANES = INTS.length();
    private static final int DOUBLE_LANES = DOUBLES.length();
    private static final int LONG_LANES = LONGS.length();
    /** For each 4-bit mask, the offsets of its set bits. */
    private static final int[][] OFFSETS = new int[16][4];

    static {
        for (int mask = 0; mask < 16; mask++) {
            int j = 0;
            for (int bit = 0; bit < 4; bit++) {
                if ((mask >>> bit & 1) != 0) {
                    OFFSETS[mask][j++] = bit;
                }
            }
        }
    }

    private SimdCompare() {
    }

    static int ints(int[] v, BinaryOp op, int c, Validity nulls, int n, int[] out) {
        long[] w = nulls.mayHaveNulls() ? nulls.words() : null;
        return switch (op) {
            case LESS -> intLt(v, c, w, n, out);
            case LESS_OR_EQUAL -> intLe(v, c, w, n, out);
            case GREATER -> intGt(v, c, w, n, out);
            default -> intGe(v, c, w, n, out);
        };
    }

    /** NaN is greatest, as in the scalar loops. */
    static int doubles(double[] v, BinaryOp op, double c, Validity nulls, int n, int[] out) {
        long[] w = nulls.mayHaveNulls() ? nulls.words() : null;
        return switch (op) {
            case LESS -> doubleLt(v, c, w, n, out);
            case LESS_OR_EQUAL -> doubleLe(v, c, w, n, out);
            case GREATER -> doubleGt(v, c, w, n, out);
            default -> doubleGe(v, c, w, n, out);
        };
    }

    /** Rows with unsigned v - lo within width, or outside. */
    static int longRange(long[] v, long lo, long width, boolean outside, Validity nulls, int n, int[] out) {
        long[] w = nulls.mayHaveNulls() ? nulls.words() : null;
        int k = 0;
        int i = 0;
        for (int bound = LONGS.loopBound(n); i < bound; i += LONG_LANES) {
            var in = LongVector.fromArray(LONGS, v, i).sub(lo).compare(VectorOperators.UNSIGNED_LE, width);
            long m = (outside ? in.not() : in).toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, LONG_LANES, out, k);
        }
        for (; i < n; i++) {
            if ((Long.compareUnsigned(v[i] - lo, width) <= 0) != outside && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    /** Writes every lane, then advances past the set ones. */
    private static int emit(long mask, int base, int lanes, int[] out, int k) {
        if (lanes == 2) {
            int[] t = OFFSETS[(int) mask & 3];
            out[k] = base + t[0];
            out[k + 1] = base + t[1];
            return k + Long.bitCount(mask & 3);
        }
        for (int j = 0; j < lanes; j += 4) {
            int m = (int) (mask >>> j) & 15;
            int[] t = OFFSETS[m];
            out[k] = base + j + t[0];
            out[k + 1] = base + j + t[1];
            out[k + 2] = base + j + t[2];
            out[k + 3] = base + j + t[3];
            k += Integer.bitCount(m);
        }
        return k;
    }

    private static boolean valid(long[] w, int row) {
        return (w[row >>> 6] & (1L << (row & 63))) != 0;
    }

    private static int intLt(int[] v, int c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = INTS.loopBound(n); i < bound; i += INT_LANES) {
            long m = IntVector.fromArray(INTS, v, i).compare(VectorOperators.LT, c).toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, INT_LANES, out, k);
        }
        for (; i < n; i++) {
            if (v[i] < c && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    private static int intLe(int[] v, int c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = INTS.loopBound(n); i < bound; i += INT_LANES) {
            long m = IntVector.fromArray(INTS, v, i).compare(VectorOperators.LE, c).toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, INT_LANES, out, k);
        }
        for (; i < n; i++) {
            if (v[i] <= c && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    private static int intGt(int[] v, int c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = INTS.loopBound(n); i < bound; i += INT_LANES) {
            long m = IntVector.fromArray(INTS, v, i).compare(VectorOperators.GT, c).toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, INT_LANES, out, k);
        }
        for (; i < n; i++) {
            if (v[i] > c && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    private static int intGe(int[] v, int c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = INTS.loopBound(n); i < bound; i += INT_LANES) {
            long m = IntVector.fromArray(INTS, v, i).compare(VectorOperators.GE, c).toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, INT_LANES, out, k);
        }
        for (; i < n; i++) {
            if (v[i] >= c && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    private static int doubleLt(double[] v, double c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = DOUBLES.loopBound(n); i < bound; i += DOUBLE_LANES) {
            long m = DoubleVector.fromArray(DOUBLES, v, i).compare(VectorOperators.LT, c).toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, DOUBLE_LANES, out, k);
        }
        for (; i < n; i++) {
            if (v[i] < c && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    private static int doubleLe(double[] v, double c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = DOUBLES.loopBound(n); i < bound; i += DOUBLE_LANES) {
            long m = DoubleVector.fromArray(DOUBLES, v, i).compare(VectorOperators.LE, c).toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, DOUBLE_LANES, out, k);
        }
        for (; i < n; i++) {
            if (v[i] <= c && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    private static int doubleGt(double[] v, double c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = DOUBLES.loopBound(n); i < bound; i += DOUBLE_LANES) {
            long m = DoubleVector.fromArray(DOUBLES, v, i).compare(VectorOperators.LE, c).not().toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, DOUBLE_LANES, out, k);
        }
        for (; i < n; i++) {
            if (!(v[i] <= c) && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }

    private static int doubleGe(double[] v, double c, long[] w, int n, int[] out) {
        int k = 0;
        int i = 0;
        for (int bound = DOUBLES.loopBound(n); i < bound; i += DOUBLE_LANES) {
            long m = DoubleVector.fromArray(DOUBLES, v, i).compare(VectorOperators.LT, c).not().toLong();
            k = emit(w == null ? m : m & w[i >>> 6] >>> (i & 63), i, DOUBLE_LANES, out, k);
        }
        for (; i < n; i++) {
            if (!(v[i] < c) && (w == null || valid(w, i))) {
                out[k++] = i;
            }
        }
        return k;
    }
}
