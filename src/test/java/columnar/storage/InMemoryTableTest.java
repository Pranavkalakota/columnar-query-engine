package columnar.storage;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchData;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InMemoryTableTest {

    private static final Schema ONE_LONG = Schema.of(Field.of("k", DataType.INT64));

    private static InMemoryTable load(String text, int batchSize) throws IOException {
        return InMemoryTable.load(new ByteArrayInputStream(text.getBytes(UTF_8)),
                ONE_LONG, DelimitedOptions.tbl(), batchSize);
    }

    private static String rows(int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            text.append(i).append("|\n");
        }
        return text.toString();
    }

    @Test
    @DisplayName("every batch holds its own chunk, not N references to the recycled last one")
    void batchesHoldDistinctData() throws IOException {
        // A recycled batch would repeat the last chunk.
        InMemoryTable table = load(rows(7), 3);
        assertEquals(3, table.batchCount());
        assertEquals(7, table.rowCount());
        List<Object> seen = new ArrayList<>();
        for (VectorBatch batch : table.batches()) {
            for (int row = 0; row < batch.rowCount(); row++) {
                seen.add(batch.column(0).valueAt(row));
            }
        }
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 5L, 6L), seen);
    }

    @Test
    @DisplayName("row and batch counts hold at every batch size, with a short final batch")
    void countsAcrossBatchSizes() throws IOException {
        for (int batchSize : new int[] {1, 2, 3, 7, 64}) {
            for (int rowCount : new int[] {0, 1, batchSize, batchSize + 1, 2 * batchSize + 1}) {
                InMemoryTable table = load(rows(rowCount), batchSize);
                String where = "batch " + batchSize + " rows " + rowCount;
                assertEquals(rowCount, table.rowCount(), where);
                int expectedBatches = (rowCount + batchSize - 1) / batchSize;
                assertEquals(expectedBatches, table.batchCount(), where);
            }
        }
    }

    @Test
    @DisplayName("an empty file makes an empty table, not a table with one empty batch")
    void emptyFile() throws IOException {
        InMemoryTable table = load("", 4);
        assertEquals(0, table.rowCount());
        assertEquals(0, table.batchCount());
        assertEquals(ONE_LONG, table.schema());
    }

    @Test
    @DisplayName("the batch list cannot be modified by a caller")
    void batchListIsUnmodifiable() throws IOException {
        InMemoryTable table = load(rows(2), 4);
        assertThrows(UnsupportedOperationException.class, () -> table.batches().clear());
    }

    @Test
    @DisplayName("a non-positive batch size is refused")
    void rejectsBadBatchSize() {
        assertThrows(IllegalArgumentException.class, () -> load(rows(1), 0));
        assertThrows(IllegalArgumentException.class, () -> load(rows(1), -1));
    }

    @Test
    @DisplayName("a real generated region.tbl loads, trailing pipe and all")
    void loadsGeneratedTpchFile(@TempDir Path dir) throws IOException {
        TpchData.generate(0.01, dir);
        Schema region = Schema.of(
                Field.of("r_regionkey", DataType.INT32),
                Field.of("r_name", DataType.VARCHAR),
                Field.of("r_comment", DataType.VARCHAR));
        InMemoryTable table = InMemoryTable.load(
                dir.resolve("region.tbl"), region, DelimitedOptions.tbl(), 2);
        assertEquals(5, table.rowCount(), "TPC-H fixes region at 5 rows");
        assertEquals(3, table.batchCount());
        List<Object> names = new ArrayList<>();
        for (VectorBatch batch : table.batches()) {
            for (int row = 0; row < batch.rowCount(); row++) {
                names.add(batch.column("r_name").valueAt(row));
            }
        }
        assertTrue(names.contains("AFRICA"), names.toString());
        assertEquals(5, names.size());
    }

    @Test
    @DisplayName("rebatching returns each row exactly once, in order, at 0, 1, B-1, B, B+1, 2B and 2B+1 rows")
    void rebatchKeepsEveryRow() throws IOException {
        for (int batchSize : new int[] {1, 2, 3, 7, 64}) {
            for (int rowCount : new int[] {0, 1, batchSize - 1, batchSize, batchSize + 1, 2 * batchSize,
                    2 * batchSize + 1}) {
                InMemoryTable source = load(rows(rowCount), 5);
                InMemoryTable rebatched = source.rebatch(batchSize);
                assertTrue(rebatched.isBatchedAt(batchSize), rowCount + " rows at " + batchSize);
                assertEquals(rowCount, rebatched.rowCount());
                assertEquals((rowCount + batchSize - 1) / batchSize, rebatched.batchCount());
                List<Object> seen = new ArrayList<>();
                for (VectorBatch batch : rebatched.batches()) {
                    for (int row = 0; row < batch.rowCount(); row++) {
                        seen.add(batch.column(0).valueAt(row));
                    }
                }
                List<Object> expected = new ArrayList<>();
                for (long i = 0; i < rowCount; i++) {
                    expected.add(i);
                }
                assertEquals(expected, seen, rowCount + " rows at " + batchSize);
            }
        }
    }

    @Test
    @DisplayName("rebatching keeps NULLs, strings and doubles, and ignores a stale selection")
    void rebatchKeepsEveryType() throws IOException {
        Schema schema = Schema.of(Field.of("k", DataType.INT64), Field.of("s", DataType.VARCHAR),
                Field.of("d", DataType.DOUBLE), Field.of("b", DataType.BOOLEAN), Field.of("day", DataType.DATE));
        String text = "1|a|1.5|true|1970-01-02|\n|\u00e9|2.5|false||\n3||-0.0|true|1969-12-31|\n4|zz||false|2000-02-29|\n";
        InMemoryTable source = InMemoryTable.load(new ByteArrayInputStream(text.getBytes(UTF_8)),
                schema, DelimitedOptions.tbl(), 3);
        source.batch(0).select(new int[] {1}, 1);
        InMemoryTable rebatched = source.rebatch(2);
        assertEquals(2, rebatched.batchCount());
        List<List<Object>> before = new ArrayList<>();
        List<List<Object>> after = new ArrayList<>();
        for (InMemoryTable table : List.of(source, rebatched)) {
            for (VectorBatch batch : table.batches()) {
                for (int row = 0; row < batch.rowCount(); row++) {
                    List<Object> values = new ArrayList<>();
                    for (int c = 0; c < schema.size(); c++) {
                        values.add(batch.column(c).valueAt(row));
                    }
                    (table == source ? before : after).add(values);
                }
            }
        }
        assertEquals(4, after.size());
        assertEquals(before, after);
    }

    @Test
    @DisplayName("a table already in shape is returned as is, and a bad size is refused")
    void rebatchShortCircuits() throws IOException {
        InMemoryTable table = load(rows(10), 4);
        assertTrue(table.isBatchedAt(4));
        assertSame(table, table.rebatch(4));
        assertTrue(!table.isBatchedAt(5));
        assertThrows(IllegalArgumentException.class, () -> table.rebatch(0));
    }
}
