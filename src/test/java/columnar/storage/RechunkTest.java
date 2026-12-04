package columnar.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RechunkTest {

    private static final Schema SCHEMA = Schema.of(
            Field.of("i", DataType.INT32), Field.of("d", DataType.DATE), Field.of("l", DataType.INT64),
            Field.of("x", DataType.DOUBLE), Field.of("b", DataType.BOOLEAN), Field.of("s", DataType.VARCHAR));

    /** Every type, with NULLs in each column. */
    private static InMemoryTable table(Random random, int rows, int batchSize) {
        List<VectorBatch> batches = new ArrayList<>();
        for (int start = 0; start < rows; start += batchSize) {
            int size = Math.min(batchSize, rows - start);
            VectorBatch batch = VectorBatch.allocate(SCHEMA, batchSize);
            for (int r = 0; r < size; r++) {
                ((IntVector) batch.column(0)).set(r, random.nextInt());
                ((IntVector) batch.column(1)).set(r, random.nextInt(40_000) - 15_000);
                ((LongVector) batch.column(2)).set(r, random.nextLong());
                ((DoubleVector) batch.column(3)).set(r, random.nextDouble());
                ((BooleanVector) batch.column(4)).set(r, random.nextBoolean());
                StringVector s = (StringVector) batch.column(5);
                if (random.nextInt(7) == 0) {
                    s.appendNull();
                } else {
                    s.append("v" + random.nextInt(50) + (random.nextBoolean() ? "😀" : ""));
                }
                for (int c = 0; c < 5; c++) {
                    if (random.nextInt(9) == 0) {
                        batch.column(c).setNull(r);
                    }
                }
            }
            batch.setRowCount(size);
            batches.add(batch);
        }
        return InMemoryTable.of(SCHEMA, batches);
    }

    private static List<List<Object>> rows(InMemoryTable table) {
        List<List<Object>> out = new ArrayList<>();
        for (VectorBatch batch : table.batches()) {
            for (int r = 0; r < batch.rowCount(); r++) {
                List<Object> row = new ArrayList<>();
                for (int c = 0; c < SCHEMA.size(); c++) {
                    row.add(batch.column(c).valueAt(r));
                }
                out.add(row);
            }
        }
        return out;
    }

    @Test
    @DisplayName("every PRD batch size keeps every value, NULLs included, in order")
    void everyBatchSizeKeepsEveryRow() {
        InMemoryTable original = table(new Random(20261204L), 2_500, 1024);
        List<List<Object>> expected = rows(original);
        for (int size : new int[] {1, 2, 3, 7, 64, 1000, 1024, 1025, 65536}) {
            InMemoryTable cut = original.withBatchSize(size);
            assertEquals(expected, rows(cut), "batch size " + size);
            assertEquals((2_500 + size - 1) / size, cut.batchCount(), "batch count at " + size);
            for (int b = 0; b < cut.batchCount() - 1; b++) {
                assertEquals(size, cut.batch(b).rowCount(), "only the last batch may be short");
            }
            assertEquals(2_500, cut.rowCount());
        }
    }

    @Test
    @DisplayName("a ragged source table recuts cleanly")
    void raggedSource() {
        InMemoryTable original = table(new Random(3L), 777, 100);
        assertEquals(rows(original), rows(original.withBatchSize(64).withBatchSize(13)));
    }

    @Test
    @DisplayName("the same size is free, and an empty table stays empty")
    void trivialCases() {
        InMemoryTable original = table(new Random(5L), 50, 16);
        assertSame(original, original.withBatchSize(16));
        InMemoryTable empty = InMemoryTable.of(SCHEMA, List.of());
        assertEquals(0, empty.withBatchSize(7).rowCount());
        assertTrue(empty.withBatchSize(7).batches().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> original.withBatchSize(0));
    }
}
