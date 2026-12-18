package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ThriftCompactReaderTest {

    private static TStruct read(int... bytes) throws ParquetException {
        byte[] b = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            b[i] = (byte) bytes[i];
        }
        return new ThriftCompactReader(b, 0, b.length).readStruct();
    }

    private static long varint(int... bytes) throws ParquetException {
        byte[] b = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            b[i] = (byte) bytes[i];
        }
        return new ThriftCompactReader(b, 0, b.length).readVarint();
    }

    @Test
    @DisplayName("short field headers carry the id delta and the type")
    void handEncodedStruct() throws ParquetException {
        TStruct s = read(0x15, 0x0A, 0x18, 0x02, 'a', 'b', 0x21, 0x46, 0x03, 0x00);
        assertEquals(5, s.i32(1));
        assertEquals("ab", s.string(2));
        assertEquals(true, s.bool(4, false));
        assertEquals(true, s.bool(7, true));
        assertEquals(-2L, s.i64(8));
    }

    @Test
    @DisplayName("unknown fields of every type are read past, and later fields still land")
    void skipsUnknownFields() throws ParquetException {
        TStruct s = read(
                0x17, 0, 0, 0, 0, 0, 0, 0xF0, 0x3F,             // 1: double 1.0
                0x19, 0x35, 0x02, 0x04, 0x06,                   // 2: list<i32> [1, 2, 3]
                0x1B, 0x02, 0x86, 0x01, 'x', 0x02, 0x01, 'y', 0x04, // 3: map<binary,i64> {x:1, y:2}
                0x1C, 0x19, 0x2C, 0x15, 0x02, 0x00, 0x15, 0x04, 0x00, 0x00, // 4: struct{1: [struct{1:1}, struct{1:2}]}
                0x1A, 0x18, 0x01, 'z',                          // 5: set<binary> {z}
                0x13, 0xFF,                                     // 6: byte -1
                0x14, 0x07,                                     // 7: i16 -4
                0x19, 0x21, 0x01, 0x02,                         // 8: list<bool> [true, false]
                0x05, 0xC8, 0x01, 0x01,                         // 100 (long form): i32 -1
                0x00);
        assertEquals(1.0, s.fields().get(1));
        assertEquals(List.of(1, 2, 3), s.list(2));
        assertEquals(2, ((Map<?, ?>) s.fields().get(3)).size());
        assertEquals(2, ((TStruct) s.struct(4)).<TStruct>list(1).get(1).i32(1));
        assertArrayEquals(new byte[] {'z'}, (byte[]) s.<Object>list(5).get(0));
        assertEquals(-1, s.i32(6));
        assertEquals(-4, s.i32(7));
        assertEquals(List.of(true, false), s.list(8));
        assertEquals(-1, s.i32(100));
    }

    @Test
    @DisplayName("a list of fifteen or more spells its size as a varint")
    void longList() throws ParquetException {
        int[] bytes = new int[4 + 20 + 1];
        bytes[0] = 0x19;
        bytes[1] = 0xF5;
        bytes[2] = 20;
        for (int i = 0; i < 20; i++) {
            bytes[3 + i] = 2 * i;
        }
        TStruct s = read(bytes);
        assertEquals(20, s.list(1).size());
        assertEquals(19, s.<Integer>list(1).get(19));
    }

    @Test
    @DisplayName("varints and zigzag at 0, -1, 1 and both ends of long")
    void varintEdges() throws ParquetException {
        assertEquals(0, ThriftCompactReader.zigzag(varint(0x00)));
        assertEquals(-1, ThriftCompactReader.zigzag(varint(0x01)));
        assertEquals(1, ThriftCompactReader.zigzag(varint(0x02)));
        assertEquals(300, varint(0xAC, 0x02));
        int[] ones = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01};
        assertEquals(Long.MIN_VALUE, ThriftCompactReader.zigzag(varint(ones)));
        ones[0] = 0xFE;
        assertEquals(Long.MAX_VALUE, ThriftCompactReader.zigzag(varint(ones)));
        for (long v : new long[] {0, -1, 1, 63, -64, 64, Integer.MIN_VALUE, Long.MIN_VALUE, Long.MAX_VALUE}) {
            long zz = (v << 1) ^ (v >> 63);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while ((zz & ~0x7FL) != 0) {
                out.write((int) ((zz & 0x7F) | 0x80));
                zz >>>= 7;
            }
            out.write((int) zz);
            byte[] b = out.toByteArray();
            assertEquals(v, ThriftCompactReader.zigzag(new ThriftCompactReader(b, 0, b.length).readVarint()));
        }
    }

    @Test
    @DisplayName("truncated, oversized or too deep input is an error, never garbage")
    void corruptInput() {
        assertThrows(ParquetException.class, () -> read(0x15));
        assertThrows(ParquetException.class, () -> read(0x18, 0x05, 'a', 0x00));
        assertThrows(ParquetException.class, () -> varint(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01));
        assertThrows(ParquetException.class, () -> read(0x1D, 0x00));
        int[] deep = new int[200];
        java.util.Arrays.fill(deep, 0x1C);
        ParquetException e = assertThrows(ParquetException.class, () -> read(deep));
        assertTrue(e.getMessage().contains("deeper"), e.getMessage());
    }
}
