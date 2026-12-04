package columnar.exec.row;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RowSelectTest {

    private static final Schema SCHEMA = Schema.of(Field.of("id", DataType.INT64),
            Field.of("v", DataType.DOUBLE), Field.of("s", DataType.VARCHAR));

    private static InMemoryTable table() {
        VectorBatch batch = VectorBatch.allocate(SCHEMA, 2);
        ((LongVector) batch.column(0)).set(0, 7);
        ((DoubleVector) batch.column(1)).set(0, 1.5);
        ((StringVector) batch.column(2)).append("x");
        ((LongVector) batch.column(0)).set(1, 8);
        batch.column(1).setNull(1);
        ((StringVector) batch.column(2)).append("y");
        batch.setRowCount(2);
        return InMemoryTable.of(SCHEMA, List.of(batch));
    }

    @Test
    @DisplayName("picks and renames columns on both row scans, typed getters included")
    void picksColumns() {
        for (RowOperator scan : List.of(new RowScan(table()), new BoxedRowScan(table()))) {
            try (RowSelect select = new RowSelect(scan, List.of("name", "value"), List.of("s", "v"))) {
                assertEquals(List.of("name", "value"), select.schema().names());
                assertEquals(DataType.DOUBLE, select.schema().type(1));
                select.open();
                Row first = select.next();
                assertEquals("x", first.getString(0));
                assertEquals(1.5, first.getDouble(1));
                assertEquals("x", first.get(0));
                Row second = select.next();
                assertEquals("y", second.get(0));
                assertTrue(second.isNull(1));
                assertNull(second.get(1));
                assertNull(select.next());
            }
        }
    }

    @Test
    @DisplayName("an unknown column or mismatched name list is refused")
    void validates() {
        assertThrows(IllegalArgumentException.class,
                () -> new RowSelect(new RowScan(table()), List.of("a"), List.of("missing")));
        assertThrows(IllegalArgumentException.class,
                () -> new RowSelect(new RowScan(table()), List.of("a", "b"), List.of("id")));
    }
}
