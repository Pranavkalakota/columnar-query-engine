package columnar.storage.csv;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ByteNumbersTest {

    private static long asLong(String text) {
        byte[] b = text.getBytes(UTF_8);
        return ByteNumbers.parseLong(b, 0, b.length);
    }

    private static int asInt(String text) {
        byte[] b = text.getBytes(UTF_8);
        return ByteNumbers.parseInt(b, 0, b.length);
    }

    private static double asDouble(String text) {
        byte[] b = text.getBytes(UTF_8);
        return ByteNumbers.parseDouble(b, 0, b.length);
    }

    private static boolean asBoolean(String text) {
        byte[] b = text.getBytes(UTF_8);
        return ByteNumbers.parseBoolean(b, 0, b.length);
    }

    @Test
    @DisplayName("both long extremes parse, which is where a negate-at-the-end parser breaks")
    void parsesLongExtremes() {
        assertEquals(Long.MIN_VALUE, asLong("-9223372036854775808"));
        assertEquals(Long.MAX_VALUE, asLong("9223372036854775807"));
        assertEquals(0L, asLong("0"));
        assertEquals(0L, asLong("-0"));
        assertEquals(42L, asLong("+42"));
        assertEquals(-7L, asLong("-7"));
    }

    @Test
    @DisplayName("random longs agree with Long.parseLong")
    void matchesJdkOnRandomValues() {
        Random random = new Random(20261018L); // fixed seed: failures reproduce
        for (int i = 0; i < 20_000; i++) {
            long value = random.nextLong();
            String text = Long.toString(value);
            assertEquals(Long.parseLong(text), asLong(text), text);
        }
    }

    @Test
    @DisplayName("overflow is detected rather than wrapped around")
    void detectsOverflow() {
        assertThrows(NumberFormatException.class, () -> asLong("9223372036854775808"));
        assertThrows(NumberFormatException.class, () -> asLong("-9223372036854775809"));
        assertThrows(NumberFormatException.class, () -> asLong("99999999999999999999999"));
    }

    @Test
    @DisplayName("malformed integers fail instead of parsing a prefix")
    void rejectsMalformedIntegers() {
        assertThrows(NumberFormatException.class, () -> asLong(""));
        assertThrows(NumberFormatException.class, () -> asLong("-"));
        assertThrows(NumberFormatException.class, () -> asLong("+"));
        assertThrows(NumberFormatException.class, () -> asLong("12a"));
        assertThrows(NumberFormatException.class, () -> asLong(" 12"));
        assertThrows(NumberFormatException.class, () -> asLong("1.5"));
    }

    @Test
    @DisplayName("an int that would truncate is refused, not silently narrowed")
    void intRangeIsEnforced() {
        assertEquals(Integer.MIN_VALUE, asInt("-2147483648"));
        assertEquals(Integer.MAX_VALUE, asInt("2147483647"));
        assertThrows(NumberFormatException.class, () -> asInt("2147483648"));
        assertThrows(NumberFormatException.class, () -> asInt("-2147483649"));
    }

    @Test
    @DisplayName("doubles parse with exponents and keep negative zero")
    void parsesDoubles() {
        assertEquals(1.5, asDouble("1.5"));
        assertEquals(-0.07, asDouble("-0.07"));
        assertEquals(1000.0, asDouble("1e3"));
        assertEquals(24710.35, asDouble("24710.35"));
        assertEquals(Long.MIN_VALUE, Double.doubleToRawLongBits(asDouble("-0.0")));
        assertThrows(NumberFormatException.class, () -> asDouble(""));
        assertThrows(NumberFormatException.class, () -> asDouble("x"));
        assertThrows(NumberFormatException.class, () -> asDouble("-"));
        assertThrows(NumberFormatException.class, () -> asDouble("."));
        assertThrows(NumberFormatException.class, () -> asDouble("1.5."));
        assertEquals(Double.NaN, asDouble("NaN"));
        assertEquals(0.1, asDouble("0.1000000000000000000000000001"));
    }

    @Test
    @DisplayName("random decimals match Double.parseDouble bit for bit")
    void doublesMatchJdkBitForBit() {
        Random random = new Random(20261205L);
        for (int trial = 0; trial < 1_000_000; trial++) {
            StringBuilder text = new StringBuilder();
            switch (random.nextInt(3)) {
                case 0 -> text.append('-');
                case 1 -> text.append('+');
                default -> { }
            }
            int whole = random.nextInt(10);
            int fraction = random.nextInt(4) == 0 ? -1 : random.nextInt(25);
            for (int d = 0; d < whole; d++) {
                text.append((char) ('0' + random.nextInt(10)));
            }
            if (fraction >= 0) {
                text.append('.');
                for (int d = 0; d < fraction; d++) {
                    text.append((char) ('0' + random.nextInt(10)));
                }
            }
            String value = text.toString();
            if (!value.matches(".*[0-9].*")) {
                continue;
            }
            assertEquals(Double.doubleToRawLongBits(Double.parseDouble(value)),
                    Double.doubleToRawLongBits(asDouble(value)), value);
        }
    }

    @Test
    @DisplayName("TPC-H style decimals parse without allocating")
    void decimalsDoNotAllocate() {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        byte[] record = "|24710.35|0.07|-0.00|1234567.89|".getBytes(UTF_8);
        double sum = 0;
        for (int i = 0; i < 10_000; i++) {
            sum += ByteNumbers.parseDouble(record, 1, 8);
        }
        long before = threads.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < 100_000; i++) {
            sum += ByteNumbers.parseDouble(record, 1, 8) + ByteNumbers.parseDouble(record, 10, 4)
                    + ByteNumbers.parseDouble(record, 15, 5) + ByteNumbers.parseDouble(record, 21, 10);
        }
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue(sum > 0);
        assertTrue(allocated < 10_000, allocated + " bytes for 400,000 parses");
    }

    @Test
    @DisplayName("booleans accept the usual spellings and reject anything else")
    void parsesBooleans() {
        for (String yes : new String[] {"t", "T", "1", "true", "TRUE", "True"}) {
            assertTrue(asBoolean(yes), yes);
        }
        for (String no : new String[] {"f", "F", "0", "false", "FALSE"}) {
            assertFalse(asBoolean(no), no);
        }
        assertThrows(IllegalArgumentException.class, () -> asBoolean("yes"));
        assertThrows(IllegalArgumentException.class, () -> asBoolean(""));
    }

    @Test
    @DisplayName("parsing reads a number from the middle of a record buffer")
    void parsesFromAnOffset() {
        byte[] record = "a|-123|b".getBytes(UTF_8);
        assertEquals(-123L, ByteNumbers.parseLong(record, 2, 4));
    }

    private static long decimal(String text, int scale) {
        byte[] b = text.getBytes(UTF_8);
        return ByteNumbers.parseDecimal(b, 0, b.length, scale);
    }

    @Test
    @DisplayName("a DECIMAL parses exactly to its unscaled long, padding short fractions")
    void parsesDecimals() {
        assertEquals(123_456, decimal("1234.56", 2));
        assertEquals(-5, decimal("-0.05", 2));
        assertEquals(1_200, decimal("12", 2));
        assertEquals(1_250, decimal("+12.5", 2));
        assertEquals(50, decimal(".5", 2));
        assertEquals(700, decimal("7.", 2));
        assertEquals(999_999_999_999_999_999L, decimal("999999999999999999", 0));
        assertEquals(new java.math.BigDecimal("98765.4321").unscaledValue().longValue(), decimal("98765.4321", 4));
    }

    @Test
    @DisplayName("extra fraction digits, junk and overflow are errors, never rounded")
    void refusesInexactDecimals() {
        for (String bad : new String[] {"1.234", "", "-", ".", "1.2.3", "1e5", "12a", "99999999999999999.99"}) {
            assertThrows(NumberFormatException.class, () -> decimal(bad, 2), bad);
        }
    }
}
