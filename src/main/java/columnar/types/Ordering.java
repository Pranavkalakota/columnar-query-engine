package columnar.types;

import java.math.BigDecimal;

import java.util.Arrays;

/** How DuckDB orders values, for sorting and comparing alike. */
public final class Ordering {

    private Ordering() {
    }

    /** NaN sorts greatest, and -0.0 equals 0.0. */
    public static int compareDoubles(double a, double b) {
        if (a < b) {
            return -1;
        }
        if (a > b) {
            return 1;
        }
        if (a == b) {
            return 0;
        }
        return Boolean.compare(Double.isNaN(a), Double.isNaN(b));
    }

    /** The evaluator's order: numerics widen, strings by code point. */
    public static int compareValues(Object a, Object b) {
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            return a instanceof Double || b instanceof Double
                    ? compareDoubles(((Number) a).doubleValue(), ((Number) b).doubleValue())
                    : exact((Number) a).compareTo(exact((Number) b));
        }
        if (a instanceof Number x && b instanceof Number y) {
            return a instanceof Double || b instanceof Double
                    ? compareDoubles(x.doubleValue(), y.doubleValue())
                    : Long.compare(x.longValue(), y.longValue());
        }
        if (a instanceof String x && b instanceof String y) {
            return compareStrings(x, y);
        }
        if (a instanceof Boolean x && b instanceof Boolean y) {
            return Boolean.compare(x, y);
        }
        throw new IllegalArgumentException("cannot compare " + a + " with " + b);
    }

    private static BigDecimal exact(Number n) {
        return n instanceof BigDecimal d ? d : BigDecimal.valueOf(n.longValue());
    }

    /** Code point order, not UTF-16 order like compareTo. */
    public static int compareStrings(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int ca = a.codePointAt(i);
            int cb = b.codePointAt(j);
            if (ca != cb) {
                return Integer.compare(ca, cb);
            }
            i += Character.charCount(ca);
            j += Character.charCount(cb);
        }
        return Boolean.compare(i < a.length(), j < b.length());
    }

    /** Unsigned UTF-8 byte order, which is code point order. */
    public static int compareUtf8(byte[] a, int aFrom, int aTo, byte[] b, int bFrom, int bTo) {
        return Integer.signum(Arrays.compareUnsigned(a, aFrom, aTo, b, bFrom, bTo));
    }
}
