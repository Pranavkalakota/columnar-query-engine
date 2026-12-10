package columnar.exec.row;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import columnar.exec.sort.SortKey;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RowTopNTest {

    private static final Schema SCHEMA = Schema.of(
            Field.of("id", DataType.INT64), Field.of("s", DataType.VARCHAR));
    private static final List<SortKey> LAST = List.of(SortKey.desc("id"));

    /** Counts up, one row at a time. */
    private static final class CountingRows implements RowOperator {
        private int rows;
        private final ObjectRow row = new ObjectRow(SCHEMA);
        private int produced;
        private int calls;

        CountingRows(int rows) {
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

        @Override
        public Row next() {
            calls++;
            if (produced >= rows) {
                return null;
            }
            row.set(0, (long) produced);
            row.set(1, "row " + produced++);
            return row;
        }

        @Override
        public void close() {
        }
    }

    @Test
    @DisplayName("limit zero never reads its input")
    void limitZeroReadsNothing() {
        CountingRows rows = new CountingRows(1000);
        RowTopN top = new RowTopN(rows, LAST, 0);
        top.open();
        assertNull(top.next());
        assertEquals(0, rows.calls);
    }

    @Test
    @DisplayName("reopening reads the input again")
    void reopenStartsOver() {
        CountingRows source = new CountingRows(50);
        RowTopN top = new RowTopN(source, LAST, 1);
        top.open();
        assertEquals("row 49", top.next().getString(1));
        source.rows = 80;
        top.open();
        assertEquals("row 79", top.next().getString(1));
        assertNull(top.next());
    }
}
