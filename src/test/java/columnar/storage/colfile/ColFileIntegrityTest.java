package columnar.storage.colfile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ColFileIntegrityTest {

    @TempDir
    Path dir;

    private Path small() throws IOException {
        Path file = dir.resolve("small.cqf");
        ColFileWriter.write(file, ColFileRoundTripTest.SCHEMA,
                ColFileRoundTripTest.batches(new Random(3), 40, 16), 16);
        return file;
    }

    private static void readEverything(Path file) throws IOException {
        try (ColFileReader reader = ColFileReader.open(file)) {
            ColFileRoundTripTest.readAll(reader, reader.schema().names());
        }
    }

    @Test
    @DisplayName("flipping any single byte of the file is detected, never read as data")
    void everyFlippedByteIsCaught() throws IOException {
        Path file = small();
        byte[] good = Files.readAllBytes(file);
        Path bad = dir.resolve("bad.cqf");
        for (int at = 0; at < good.length; at++) {
            byte[] copy = good.clone();
            copy[at] ^= 0x10;
            Files.write(bad, copy);
            int where = at;
            assertThrows(CorruptFileException.class, () -> readEverything(bad), "byte " + where + " of " + good.length);
        }
    }

    @Test
    @DisplayName("a file cut short anywhere fails with a clear error")
    void truncationIsCaught() throws IOException {
        byte[] good = Files.readAllBytes(small());
        Path cut = dir.resolve("cut.cqf");
        for (int length = 0; length < good.length; length++) {
            Files.write(cut, Arrays.copyOf(good, length));
            int at = length;
            assertThrows(CorruptFileException.class, () -> readEverything(cut), "cut at " + at);
        }
    }

    @Test
    @DisplayName("reading 2 of 16 columns reads exactly those columns' chunks")
    void projectionReadsOnlyItsColumns() throws IOException {
        List<Field> fields = new ArrayList<>();
        for (int c = 0; c < 16; c++) {
            fields.add(Field.of("c" + c, DataType.INT64));
        }
        Schema schema = Schema.of(fields);
        VectorBatch batch = VectorBatch.allocate(schema, 10_000);
        for (int c = 0; c < 16; c++) {
            for (int r = 0; r < 10_000; r++) {
                ((LongVector) batch.column(c)).set(r, r * (c + 1L));
            }
        }
        batch.setRowCount(10_000);
        Path file = dir.resolve("wide.cqf");
        ColFileWriter.write(file, schema, List.of(batch), 4096);
        try (ColFileReader reader = ColFileReader.open(file)) {
            long expected = 0;
            for (int g = 0; g < reader.rowGroupCount(); g++) {
                VectorBatch read = reader.read(g, List.of("c3", "c11"));
                assertEquals(4L * (g * 4096 + 5), ((LongVector) read.column(0)).get(5));
                expected += reader.chunk(g, 3).length() + reader.chunk(g, 11).length();
            }
            assertEquals(expected, reader.chunkBytesRead());
            assertTrue(reader.chunkBytesRead() * 8 <= Files.size(file), reader.chunkBytesRead() + " bytes read");
        }
    }

    @Test
    @DisplayName("an empty table writes a valid file with no row groups")
    void emptyTable() throws IOException {
        Path file = dir.resolve("empty.cqf");
        ColFileWriter.write(file, ColFileRoundTripTest.SCHEMA, List.of(), 100);
        try (ColFileReader reader = ColFileReader.open(file)) {
            assertEquals(0, reader.rowGroupCount());
            assertEquals(ColFileRoundTripTest.SCHEMA.fields(), reader.schema().fields());
        }
    }

    @Test
    @DisplayName("10,000 opens and closes, good and corrupt, leak no file handles")
    void handlesAreClosed() throws IOException {
        Path good = small();
        Path bad = dir.resolve("bad-magic.cqf");
        byte[] bytes = Files.readAllBytes(good);
        bytes[bytes.length - 1] ^= 1;
        Files.write(bad, bytes);
        com.sun.management.UnixOperatingSystemMXBean os =
                (com.sun.management.UnixOperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        long before = os.getOpenFileDescriptorCount();
        for (int i = 0; i < 5_000; i++) {
            try (ColFileReader reader = ColFileReader.open(good)) {
                reader.read(0, List.of("s"));
            }
            assertThrows(CorruptFileException.class, () -> ColFileReader.open(bad).close());
        }
        assertTrue(os.getOpenFileDescriptorCount() <= before + 2,
                before + " descriptors before, " + os.getOpenFileDescriptorCount() + " after");
    }
}
