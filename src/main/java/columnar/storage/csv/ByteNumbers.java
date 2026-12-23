package columnar.storage.csv;

import java.nio.charset.StandardCharsets;

/** Parses numbers from bytes, without a String. */
public final class ByteNumbers {

    private ByteNumbers() {
    }

    public static long parseLong(byte[] bytes, int offset, int length) {
        if (length == 0) {
            throw new NumberFormatException("empty number");
        }
        int i = offset;
        int end = offset + length;
        boolean negative = bytes[i] == '-';
        if (negative || bytes[i] == '+') {
            i++;
        }
        if (i == end) {
            throw new NumberFormatException("a sign is not a number: " + text(bytes, offset, length));
        }
        long limit = negative ? Long.MIN_VALUE : -Long.MAX_VALUE;
        long multiplyLimit = limit / 10;
        long result = 0;
        while (i < end) {
            int digit = bytes[i++] - '0';
            if (digit < 0 || digit > 9) {
                throw new NumberFormatException("not a number: " + text(bytes, offset, length));
            }
            if (result < multiplyLimit) {
                throw new NumberFormatException("out of range for a long: " + text(bytes, offset, length));
            }
            result *= 10;
            if (result < limit + digit) {
                throw new NumberFormatException("out of range for a long: " + text(bytes, offset, length));
            }
            result -= digit;
        }
        return negative ? result : -result;
    }

    /** Parses an int, rejecting a value that would silently truncate. */
    public static int parseInt(byte[] bytes, int offset, int length) {
        long value = parseLong(bytes, offset, length);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new NumberFormatException("out of range for an int: " + text(bytes, offset, length));
        }
        return (int) value;
    }

    /** Parses a double, without a String when the digits allow. */
    public static double parseDouble(byte[] bytes, int offset, int length) {
        if (length == 0) {
            throw new NumberFormatException("empty number");
        }
        double fast = exactDecimal(bytes, offset, length);
        return !Double.isNaN(fast) ? fast : Double.parseDouble(text(bytes, offset, length));
    }

    private static final double[] POWERS_OF_TEN = new double[23];

    static {
        POWERS_OF_TEN[0] = 1;
        for (int i = 1; i < POWERS_OF_TEN.length; i++) {
            POWERS_OF_TEN[i] = POWERS_OF_TEN[i - 1] * 10;
        }
    }

    /** Clinger's fast path; NaN means fall back to the JDK. */
    private static double exactDecimal(byte[] bytes, int offset, int length) {
        int i = offset;
        int end = offset + length;
        boolean negative = bytes[i] == '-';
        if (negative || bytes[i] == '+') {
            i++;
        }
        long mantissa = 0;
        int digits = 0;
        int fraction = -1;
        for (; i < end; i++) {
            int b = bytes[i];
            if (b == '.' && fraction < 0) {
                fraction = 0;
                continue;
            }
            if (b < '0' || b > '9' || ++digits > 15) {
                return Double.NaN;
            }
            mantissa = mantissa * 10 + (b - '0');
            if (fraction >= 0) {
                fraction++;
            }
        }
        if (digits == 0) {
            return Double.NaN;
        }
        double value = fraction > 0 ? mantissa / POWERS_OF_TEN[fraction] : mantissa;
        return negative ? -value : value;
    }

    /** Parses a boolean. */
    public static boolean parseBoolean(byte[] bytes, int offset, int length) {
        if (length == 1) {
            byte b = bytes[offset];
            if (b == 't' || b == 'T' || b == '1') {
                return true;
            }
            if (b == 'f' || b == 'F' || b == '0') {
                return false;
            }
        }
        String value = text(bytes, offset, length);
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        throw new IllegalArgumentException("not a boolean: " + value);
    }

    /** Exact: more fraction digits than the scale is an error. */
    public static long parseDecimal(byte[] bytes, int offset, int length, int scale) {
        int i = offset;
        int end = offset + length;
        boolean negative = length > 0 && bytes[i] == '-';
        if (negative || length > 0 && bytes[i] == '+') {
            i++;
        }
        long result = 0;
        int digits = 0;
        int fraction = -1;
        try {
            for (; i < end; i++) {
                int digit = bytes[i] - '0';
                if (bytes[i] == '.' && fraction < 0) {
                    fraction = 0;
                    continue;
                }
                if (digit < 0 || digit > 9) {
                    throw new NumberFormatException("not a decimal: " + text(bytes, offset, length));
                }
                result = Math.addExact(Math.multiplyExact(result, 10), digit);
                digits++;
                fraction += fraction >= 0 ? 1 : 0;
            }
            int places = Math.max(fraction, 0);
            if (digits == 0 || places > scale) {
                throw new NumberFormatException("not a DECIMAL with scale " + scale + ": " + text(bytes, offset, length));
            }
            result = Math.multiplyExact(result, columnar.types.Decimals.power(scale - places));
        } catch (ArithmeticException e) {
            throw new NumberFormatException("out of range for a DECIMAL: " + text(bytes, offset, length));
        }
        return negative ? -result : result;
    }

    private static String text(byte[] bytes, int offset, int length) {
        return new String(bytes, offset, length, StandardCharsets.UTF_8);
    }
}
