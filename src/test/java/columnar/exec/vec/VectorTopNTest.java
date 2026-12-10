package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.exec.sort.SortKey;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VectorTopNTest {

    private static final Schema SCHEMA = Schema.of(
            Field.of("id", DataType.INT64), Field.of("s", DataType.VARCHAR), Field.of("same", DataType.INT64));
    private static final List<SortKey> LAST = List.of(SortKey.desc("id"));

    /** Counts up, shuffled per batch, so late rows win descending. */
    private static final class Counting implements VectorOperator {
        private int rows;
        private int noise = 1;
        private final VectorBatch batch = VectorBatch.allocate(SCHEMA, 100);
        private int produced;
        private int calls;

        Counting(int rows) {
            this.rows = rows;
        }

        @Override
        public Schema schema() {
            return SCHEMA;
        }

        @Override
        public void open() {
            produced = 0;
        }

        /** Reuses one batch, so a missed copy shows up. */
        @Override
        public VectorBatch next() {
            calls++;
            if (produced >= rows) {
                return null;
            }
            batch.reset(100);
            int n = Math.min(100, rows - produced);
            for (int r = 0; r < n; r++) {
                int id = produced + r * 37 % 100 + (int) ((produced + r) * 7919L % noise);
                ((LongVector) batch.column(0)).set(r, id);
                ((LongVector) batch.column(2)).set(r, 7);
                ((StringVector) batch.column(1)).append("row " + id);
            }
            produced += n;
            batch.setRowCount(n);
            return batch;
        }

        @Override
        public void close() {
        }
    }

    private static List<String> drain(VectorOperator op, int batchSize) {
        List<String> out = new ArrayList<>();
        VectorBatch batch;
        while ((batch = op.next()) != null) {
            assertTrue(batch.selectedCount() <= batchSize, "a batch must respect the requested size");
            for (int r = 0; r < batch.selectedCount(); r++) {
                out.add((String) batch.column(1).valueAt(batch.rowIndex(r)));
            }
        }
        return out;
    }

    private static List<String> lastRows(int total, int n) {
        List<String> out = new ArrayList<>();
        for (int i = total - 1; i >= total - n; i--) {
            out.add("row " + i);
        }
        return out;
    }

    @Test
    @DisplayName("memory stays bounded even when every row wins")
    void boundedMemory() {
        for (int limit : new int[] {1, 10, 5_000}) {
            VectorTopN top = new VectorTopN(new Counting(200_000), LAST, limit, 64);
            top.open();
            assertEquals(lastRows(200_000, limit), drain(top, 64));
            int bound = limit + Math.max(limit, 4096) + 100;
            assertTrue(top.bufferedRows() <= bound, top.bufferedRows() + " rows held, expected at most " + bound);
            top.close();
        }
    }

    @Test
    @DisplayName("compacting mid-stream still matches a full sort")
    void compactionMatchesSort() {
        Counting source = new Counting(60_000);
        source.noise = 5003;
        VectorSort sort = new VectorSort(source, LAST, 64);
        sort.open();
        List<String> all = drain(sort, 64);
        for (int limit : new int[] {10, 1_000, 3_000}) {
            VectorTopN top = new VectorTopN(source, LAST, limit, 64);
            top.open();
            assertEquals(all.subList(0, limit), drain(top, 64), "limit " + limit);
        }
    }

    @Test
    @DisplayName("losing rows are never copied")
    void losersAreNotCopied() {
        for (String key : List.of("id", "same")) {
            VectorTopN top = new VectorTopN(new Counting(200_000), List.of(SortKey.asc(key)), 10, 64);
            top.open();
            assertEquals(10, drain(top, 64).size());
            assertEquals(100, top.bufferedRows(), "only the first batch, sorting by " + key);
            top.close();
        }
    }

    @Test
    @DisplayName("limit zero never reads its input")
    void limitZeroReadsNothing() {
        Counting source = new Counting(1000);
        VectorTopN top = new VectorTopN(source, LAST, 0, 64);
        top.open();
        assertNull(top.next());
        assertEquals(0, source.calls);
    }

    @Test
    @DisplayName("reopening reads the input again")
    void reopenStartsOver() {
        for (int total : new int[] {9_000, 12_000}) {
            assertEquals(lastRows(total, 150), reopened(LAST, total));
        }
        List<String> first = new ArrayList<>(lastRows(150, 150));
        Collections.reverse(first);
        assertEquals(first, reopened(List.of(SortKey.asc("id")), 9_000));
    }

    /** Runs over 5,000 rows, then again over total rows. */
    private static List<String> reopened(List<SortKey> keys, int total) {
        Counting source = new Counting(5_000);
        VectorTopN top = new VectorTopN(source, keys, 150, 64);
        top.open();
        drain(top, 64);
        source.rows = total;
        top.open();
        return drain(top, 64);
    }
}
