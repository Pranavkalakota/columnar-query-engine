package columnar.storage.colfile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.types.DataType;
import columnar.types.Dates;
import columnar.types.Field;
import columnar.types.Ordering;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ColFileRoundTripTest {

    static final Schema SCHEMA = Schema.of(Field.of("i", DataType.INT32), Field.of("l", DataType.INT64),
            Field.of("d", DataType.DOUBLE), Field.of("b", DataType.BOOLEAN), Field.of("dt", DataType.DATE),
            Field.of("s", DataType.VARCHAR));
    private static final int[] INTS = {0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE};
    private static final long[] LONGS = {0, -1, Long.MIN_VALUE, Long.MAX_VALUE};
    private static final double[] DOUBLES = {0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY,
        Double.NEGATIVE_INFINITY, Double.MIN_VALUE, -Double.MAX_VALUE, 1.5};
    private static final int[] DAYS = {0, -1, Dates.MIN_EPOCH_DAY, Dates.MAX_EPOCH_DAY};
    private static final String[] STRINGS = {"", "a", "é", "😀", "～", "x".repeat(5000)};

    @TempDir
    Path dir;

    /** Random rows mixing edge values, NULLs in every column. */
    static List<VectorBatch> batches(Random random, int rows, int batchSize) {
        List<VectorBatch> out = new ArrayList<>();
        for (int start = 0; start < rows; start += batchSize) {
            int n = Math.min(batchSize, rows - start);
            VectorBatch batch = VectorBatch.allocate(SCHEMA, n);
            for (int r = 0; r < n; r++) {
                boolean edge = random.nextBoolean();
                for (int c = 0; c < SCHEMA.size(); c++) {
                    ColumnVector v = batch.column(c);
                    boolean isNull = random.nextInt(6) == 0;
                    switch (v) {
                        case IntVector x when x.type() == DataType.DATE ->
                            x.set(r, edge ? DAYS[random.nextInt(DAYS.length)] : random.nextInt(30_000));
                        case IntVector x -> x.set(r, edge ? INTS[random.nextInt(INTS.length)] : random.nextInt());
                        case LongVector x -> x.set(r, edge ? LONGS[random.nextInt(LONGS.length)] : random.nextLong());
                        case DoubleVector x ->
                            x.set(r, edge ? DOUBLES[random.nextInt(DOUBLES.length)] : random.nextGaussian());
                        case BooleanVector x -> x.set(r, random.nextBoolean());
                        case StringVector x -> {
                            if (isNull) {
                                x.appendNull();
                            } else {
                                x.append(edge ? STRINGS[random.nextInt(STRINGS.length)] : "v" + random.nextInt(50));
                            }
                        }
                        default -> throw new IllegalStateException();
                    }
                    if (isNull && !(v instanceof StringVector)) {
                        v.setNull(r);
                    }
                }
            }
            batch.setRowCount(n);
            out.add(batch);
        }
        return out;
    }

    static List<List<Object>> rows(List<VectorBatch> batches) {
        List<List<Object>> rows = new ArrayList<>();
        for (VectorBatch batch : batches) {
            for (int r = 0; r < batch.rowCount(); r++) {
                List<Object> row = new ArrayList<>();
                for (int c = 0; c < batch.schema().size(); c++) {
                    row.add(batch.column(c).valueAt(r));
                }
                rows.add(row);
            }
        }
        return rows;
    }

    static List<VectorBatch> readAll(ColFileReader reader, List<String> columns) throws IOException {
        List<VectorBatch> batches = new ArrayList<>();
        for (int g = 0; g < reader.rowGroupCount(); g++) {
            batches.add(reader.read(g, columns));
        }
        return batches;
    }

    @Test
    @DisplayName("every type round-trips, NULLs, NaN, -0.0 and extremes included, at any group size and codec")
    void roundTrips() throws IOException {
        Random random = new Random(20261205L);
        for (Codec codec : Codec.values()) {
            for (int group : new int[] {1, 3, 1000, ColFileWriter.DEFAULT_ROW_GROUP}) {
                for (int rows : new int[] {0, 1, 2, 999, 1000, 1001, 2001, 5000}) {
                    roundTrip(random, codec, group, rows);
                }
            }
        }
    }

    private void roundTrip(Random random, Codec codec, int group, int rows) throws IOException {
        List<VectorBatch> source = batches(random, rows, 1 + random.nextInt(1500));
        Path file = dir.resolve(codec + "_" + group + "_" + rows + ".cqf");
        ColFileWriter.write(file, SCHEMA, source, group, null, codec);
        try (ColFileReader reader = ColFileReader.open(file)) {
            assertEquals(SCHEMA.fields(), reader.schema().fields());
            assertEquals((rows + group - 1) / group, reader.rowGroupCount(), "groups for " + rows);
            assertEquals(rows(source), rows(readAll(reader, SCHEMA.names())), codec + " " + group + "/" + rows);
        }
    }

    @Test
    @DisplayName("a forced encoding is used wherever it applies, PLAIN elsewhere, and reads back")
    void forcedEncoding() throws IOException {
        List<VectorBatch> source = batches(new Random(11), 3000, 512);
        for (Encoding only : Encoding.values()) {
            int used = 0;
            // One-row groups are a single run, so RLE always applies.
            for (int group : new int[] {1, 100}) {
                Path file = dir.resolve(only + "_" + group + ".cqf");
                ColFileWriter.write(file, SCHEMA, source, group, only, Codec.LZ4);
                try (ColFileReader reader = ColFileReader.open(file)) {
                    assertEquals(rows(source), rows(readAll(reader, SCHEMA.names())), only.name());
                    for (int g = 0; g < reader.rowGroupCount(); g++) {
                        for (int c = 0; c < SCHEMA.size(); c++) {
                            ColumnVector v = reader.read(g, List.of(SCHEMA.field(c).name())).column(0);
                            ChunkMeta chunk = reader.chunk(g, c);
                            boolean applies = Chunks.candidates(v, reader.rowCount(g), chunk.stats().nullCount())
                                    .containsKey(only);
                            assertEquals(applies ? only : Encoding.PLAIN, chunk.encoding(), only + " " + g + "/" + c);
                            used += chunk.encoding() == only ? 1 : 0;
                        }
                    }
                }
            }
            assertTrue(used > 0, only + " never applied");
        }
    }

    @Test
    @DisplayName("zone maps hold the true min and max, skipping NULLs and NaN")
    void statsAreExact() throws IOException {
        List<VectorBatch> source = batches(new Random(7), 3000, 700);
        Path file = dir.resolve("stats.cqf");
        ColFileWriter.write(file, SCHEMA, source, 1000);
        List<List<Object>> rows = rows(source);
        try (ColFileReader reader = ColFileReader.open(file)) {
            for (int g = 0; g < reader.rowGroupCount(); g++) {
                List<List<Object>> group = rows.subList(g * 1000, Math.min(rows.size(), (g + 1) * 1000));
                ColumnVector d = reader.read(g, List.of("d")).column(0);
                for (int c = 0; c < SCHEMA.size(); c++) {
                    ChunkStats stats = reader.chunk(g, c).stats();
                    int column = c;
                    long nulls = group.stream().filter(r -> r.get(column) == null).count();
                    assertEquals(nulls, stats.nullCount(), "nulls in " + c);
                    Object lo = null;
                    Object hi = null;
                    for (List<Object> row : group) {
                        Object v = row.get(c) instanceof LocalDate date ? (int) date.toEpochDay() : row.get(c);
                        if (v == null || v instanceof Double x && x.isNaN()) {
                            continue;
                        }
                        lo = lo == null || compare(v, lo) < 0 ? v : lo;
                        hi = hi == null || compare(v, hi) > 0 ? v : hi;
                    }
                    assertEquals(lo, stats.min(), "min of " + c);
                    assertEquals(hi, stats.max(), "max of " + c);
                }
                boolean nan = false;
                for (int r = 0; r < d.capacity(); r++) {
                    nan |= !d.isNull(r) && Double.isNaN(((DoubleVector) d).get(r));
                }
                assertEquals(nan, reader.chunk(g, 2).stats().hasNaN());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static int compare(Object a, Object b) {
        if (a instanceof Double x) {
            return Ordering.compareDoubles(x, (Double) b);
        }
        if (a instanceof String x) {
            return Ordering.compareStrings(x, (String) b);
        }
        return ((Comparable<Object>) a).compareTo(b);
    }

    @Test
    @DisplayName("an all-NULL chunk has no min or max")
    void allNullChunk() throws IOException {
        Schema one = Schema.of(Field.of("x", DataType.DOUBLE));
        VectorBatch batch = VectorBatch.allocate(one, 3);
        for (int r = 0; r < 3; r++) {
            batch.column(0).setNull(r);
        }
        batch.setRowCount(3);
        Path file = dir.resolve("nulls.cqf");
        ColFileWriter.write(file, one, List.of(batch), 10);
        try (ColFileReader reader = ColFileReader.open(file)) {
            assertNull(reader.chunk(0, 0).stats().min());
            assertEquals(3, reader.chunk(0, 0).stats().nullCount());
        }
    }
}
