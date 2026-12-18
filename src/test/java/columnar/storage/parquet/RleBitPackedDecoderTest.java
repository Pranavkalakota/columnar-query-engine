package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RleBitPackedDecoderTest {

    /** A reference encoder that chooses run kinds itself. */
    private static final class Encoder {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final int width;

        Encoder(int width) {
            this.width = width;
        }

        void varint(long v) {
            while ((v & ~0x7FL) != 0) {
                out.write((int) ((v & 0x7F) | 0x80));
                v >>>= 7;
            }
            out.write((int) v);
        }

        void rle(int value, int count) {
            varint((long) count << 1);
            for (int i = 0; i < (width + 7) / 8; i++) {
                out.write(value >>> (8 * i));
            }
        }

        /** Pads the last group of eight with zeros. */
        void packed(int[] values, int from, int count) {
            int groups = (count + 7) / 8;
            varint(((long) groups << 1) | 1);
            long acc = 0;
            int bits = 0;
            for (int i = 0; i < groups * 8; i++) {
                long v = i < count ? values[from + i] & 0xffffffffL : 0;
                acc |= v << bits;
                bits += width;
                while (bits >= 8) {
                    out.write((int) acc);
                    acc >>>= 8;
                    bits -= 8;
                }
            }
        }
    }

    private static int[] decode(byte[] bytes, int width, int n) throws ParquetException {
        int[] out = new int[n];
        new RleBitPackedDecoder(bytes, 0, bytes.length, width).read(out, 0, n);
        return out;
    }

    @Test
    @DisplayName("the spec's example: 0 to 7 packed at width 3")
    void specExample() throws ParquetException {
        byte[] bytes = {0x03, (byte) 0x88, (byte) 0xC6, (byte) 0xFA};
        assertArrayEquals(new int[] {0, 1, 2, 3, 4, 5, 6, 7}, decode(bytes, 3, 8));
    }

    @Test
    @DisplayName("every width 0 to 32, runs of 1, 8, 9 and 100,000, groups split at eight")
    void everyWidthAndRunShape() throws ParquetException {
        Random random = new Random(8);
        for (int width = 0; width <= 32; width++) {
            long bound = 1L << width;
            for (int[] shape : new int[][] {{1}, {8}, {9}, {100_000}, {7, 1, 8, 9, 16, 17}, {3, 100_000, 1}}) {
                for (boolean packedFirst : new boolean[] {true, false}) {
                    Encoder e = new Encoder(width);
                    int total = 0;
                    for (int len : shape) {
                        total += len;
                    }
                    int[] expected = new int[total];
                    int at = 0;
                    boolean packed = packedFirst;
                    for (int len : shape) {
                        for (int i = 0; i < len; i++) {
                            expected[at + i] = (int) (random.nextLong() & (bound - 1));
                        }
                        if (packed && len % 8 == 0 || packed && at + len == total) {
                            e.packed(expected, at, len);
                        } else {
                            java.util.Arrays.fill(expected, at, at + len, expected[at]);
                            e.rle(expected[at], len);
                        }
                        at += len;
                        packed = !packed;
                    }
                    assertArrayEquals(expected, decode(e.out.toByteArray(), width, total), "width " + width);
                }
            }
        }
    }

    @Test
    @DisplayName("data that stops inside a run is an error")
    void truncated() {
        Encoder e = new Encoder(5);
        e.packed(new int[16], 0, 16);
        byte[] bytes = e.out.toByteArray();
        byte[] cut = java.util.Arrays.copyOf(bytes, bytes.length - 1);
        assertThrows(ParquetException.class, () -> decode(cut, 5, 16));
        assertThrows(ParquetException.class, () -> decode(new byte[] {0x04}, 8, 2));
        assertThrows(ParquetException.class, () -> new RleBitPackedDecoder(bytes, 0, 1, 33));
    }
}
