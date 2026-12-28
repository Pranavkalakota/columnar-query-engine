package columnar.storage.colfile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Lz4ColFileTest {

    @TempDir
    Path dir;

    private static final Schema SCHEMA = Schema.of(Field.of("step", DataType.INT32), Field.of("noise", DataType.DOUBLE));

    /** One column LZ4 shrinks, one of random bits. */
    private static VectorBatch batch(int rows) {
        Random random = new Random(5);
        VectorBatch batch = VectorBatch.allocate(SCHEMA, rows);
        for (int i = 0; i < rows; i++) {
            ((IntVector) batch.column(0)).set(i, i / 3 * 1_000_003);
            ((DoubleVector) batch.column(1)).set(i, Double.longBitsToDouble(random.nextLong() >>> 2));
        }
        batch.setRowCount(rows);
        return batch;
    }

    @Test
    @DisplayName("LZ4 is kept for a chunk only where it saves bytes, and the file reads back")
    void keptOnlyWhereItSaves() throws IOException {
        Path none = dir.resolve("none.cqf");
        Path lz4 = dir.resolve("lz4.cqf");
        ColFileWriter.write(none, SCHEMA, List.of(batch(10_000)), 4096, null, Codec.NONE);
        ColFileWriter.write(lz4, SCHEMA, List.of(batch(10_000)), 4096, null, Codec.LZ4);
        try (ColFileReader plain = ColFileReader.open(none); ColFileReader packed = ColFileReader.open(lz4)) {
            for (int g = 0; g < packed.rowGroupCount(); g++) {
                ChunkMeta step = packed.chunk(g, 0);
                assertEquals(Codec.LZ4, step.codec());
                assertTrue(step.length() < step.rawLength(), step.toString());
                assertEquals(plain.chunk(g, 0).length(), step.rawLength());
                assertEquals(Codec.NONE, packed.chunk(g, 1).codec());
                assertEquals(Codec.NONE, plain.chunk(g, 0).codec());
            }
            List<String> all = SCHEMA.names();
            assertEquals(ColFileRoundTripTest.rows(ColFileRoundTripTest.readAll(plain, all)),
                    ColFileRoundTripTest.rows(ColFileRoundTripTest.readAll(packed, all)));
            assertTrue(Files.size(lz4) < Files.size(none));
        }
    }

    @Test
    @DisplayName("a block round-trips, and nothing is compressed that would not shrink")
    void blockRoundTrip() throws CorruptFileException {
        byte[] raw = "abcabcabcabcabcabcabcabcabcabcabcabcabcabc".repeat(40).getBytes(StandardCharsets.US_ASCII);
        byte[] packed = Lz4.compress(raw);
        assertTrue(packed.length < raw.length);
        assertArrayEquals(raw, Lz4.decompress(packed, raw.length));
        byte[] random = new byte[4096];
        new Random(9).nextBytes(random);
        assertNull(Lz4.compress(random));
        assertNull(Lz4.compress(new byte[0]));
    }

    @Test
    @DisplayName("a bad LZ4 block or length is a corrupt-file error, not garbage or a huge allocation")
    void badBlocksAreRefused() {
        byte[] raw = "0123456789".repeat(200).getBytes(StandardCharsets.US_ASCII);
        byte[] packed = Lz4.compress(raw);
        assertThrows(CorruptFileException.class, () -> Lz4.decompress(packed, raw.length - 1));
        assertThrows(CorruptFileException.class, () -> Lz4.decompress(packed, raw.length + 1));
        assertThrows(CorruptFileException.class, () -> Lz4.decompress(Arrays.copyOf(packed, packed.length - 3),
                raw.length));
        // Refused from the lengths alone, before allocating 2 GB.
        CorruptFileException huge = assertThrows(CorruptFileException.class,
                () -> Lz4.decompress(packed, Integer.MAX_VALUE));
        assertTrue(huge.getMessage().contains("cannot hold"), huge.getMessage());
        assertThrows(CorruptFileException.class, () -> Lz4.decompress(packed, -1));
        Random random = new Random(3);
        for (int round = 0; round < 2000; round++) {
            byte[] broken = packed.clone();
            broken[random.nextInt(broken.length)] ^= (byte) (1 + random.nextInt(255));
            try {
                byte[] out = Lz4.decompress(broken, raw.length);
                assertEquals(raw.length, out.length);
            } catch (CorruptFileException expected) {
                // Refusing is the other allowed outcome.
            }
        }
    }

    @Test
    @DisplayName("a version 1 colfile is refused by name")
    void oldVersionRefused() throws IOException {
        Path file = dir.resolve("old.cqf");
        ColFileWriter.write(file, SCHEMA, List.of(batch(10)), 100);
        byte[] bytes = Files.readAllBytes(file);
        System.arraycopy(ColFileWriter.OLD_MAGIC, 0, bytes, 0, 4);
        Files.write(file, bytes);
        CorruptFileException e = assertThrows(CorruptFileException.class, () -> ColFileReader.open(file));
        assertTrue(e.getMessage().contains("version 1"), e.getMessage());
    }
}
