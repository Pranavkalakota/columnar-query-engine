package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.vector.BooleanVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.StringVector;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PlainTest {

    private static final int[] ALL = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};

    private static ByteBuffer le(int capacity) {
        return ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN);
    }

    @Test
    @DisplayName("PLAIN ints, floats, bit-packed booleans and strings land on their rows")
    void plainValues() throws ParquetException {
        ByteBuffer ints = le(12).putInt(7).putInt(-1).putInt(Integer.MIN_VALUE).flip();
        IntVector iv = IntVector.ints(6);
        Plain.read(ints, ParquetSchema.INT32, iv, new int[] {0, 3, 5}, 3);
        assertEquals(-1, iv.get(3));
        assertEquals(Integer.MIN_VALUE, iv.get(5));

        ByteBuffer floats = le(8).putFloat(1.5f).putFloat(-0.25f).flip();
        DoubleVector dv = new DoubleVector(2);
        Plain.read(floats, ParquetSchema.FLOAT, dv, ALL, 2);
        assertEquals(-0.25, dv.get(1));

        ByteBuffer bits = le(3).put((byte) 0b1010_0101).put((byte) 0b0001_0011).put((byte) 0x7f).flip();
        BooleanVector bv = new BooleanVector(13);
        Plain.read(bits, ParquetSchema.BOOLEAN, bv, ALL, 13);
        assertEquals("[true, false, true, false, false, true, false, true, true, true, false, false, true]",
                Arrays.toString(java.util.stream.IntStream.range(0, 13).mapToObj(bv::get).toArray()));
        assertEquals(2, bits.position());

        byte[] e = "é".getBytes(StandardCharsets.UTF_8);
        ByteBuffer strings = le(4 + 3 + 4 + 4 + e.length).putInt(3).put("abc".getBytes(StandardCharsets.UTF_8))
                .putInt(0).putInt(e.length).put(e).flip();
        StringVector sv = new StringVector(6);
        Plain.read(strings, ParquetSchema.BYTE_ARRAY, sv, new int[] {1, 2, 4}, 3);
        Plain.padNulls(sv, 6);
        assertEquals(Arrays.asList(null, "abc", "", null, "é", null),
                java.util.stream.IntStream.range(0, 6).mapToObj(sv::valueAt).toList());
    }

    @Test
    @DisplayName("an overlong string or an out-of-range dictionary index is an error")
    void badInput() {
        ByteBuffer overlong = le(8).putInt(100).putInt(0).flip();
        assertThrows(ParquetException.class,
                () -> Plain.read(overlong, ParquetSchema.BYTE_ARRAY, new StringVector(1), ALL, 1));
        IntVector dict = IntVector.ints(2);
        assertThrows(ParquetException.class,
                () -> Plain.lookup(dict, new int[] {0, 2}, IntVector.ints(2), ALL, 2));
    }

    @Test
    @DisplayName("dictionary lookups copy entries, strings included")
    void lookups() throws ParquetException {
        StringVector dict = new StringVector(2);
        dict.append("lo");
        dict.append("hi");
        StringVector out = new StringVector(4);
        Plain.lookup(dict, new int[] {1, 1, 0}, out, new int[] {0, 2, 3}, 3);
        assertEquals(Arrays.asList("hi", null, "hi", "lo"),
                java.util.stream.IntStream.range(0, 4).mapToObj(out::valueAt).toList());
    }
}
