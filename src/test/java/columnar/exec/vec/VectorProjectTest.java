package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VectorProjectTest {

    private static final Schema SCHEMA = Schema.of(Field.of("id", DataType.INT64), Field.of("v", DataType.DOUBLE));

    private static InMemoryTable table() {
        VectorBatch batch = VectorBatch.allocate(SCHEMA, 6);
        for (int r = 0; r < 6; r++) {
            ((LongVector) batch.column(0)).set(r, r);
            ((DoubleVector) batch.column(1)).set(r, r * 1.5);
        }
        batch.column(1).setNull(3);
        batch.setRowCount(6);
        return InMemoryTable.of(SCHEMA, List.of(batch));
    }

    @Test
    @DisplayName("columns pass through without a copy and the selection survives")
    void passesColumnsThrough() {
        InMemoryTable table = table();
        Expr keep = Expr.col("v").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(3.0));
        try (VectorProject project = new VectorProject(new VectorFilter(new VectorScan(table), keep),
                List.of("v2", "key"), List.of(Expr.col("v"), Expr.col("id")))) {
            project.open();
            VectorBatch batch = project.next();
            assertEquals(List.of("v2", "key"), batch.schema().names());
            assertSame(table.batch(0).column(1), batch.column(0));
            assertEquals(3, batch.selectedCount());
            assertEquals(2, batch.rowIndex(0));
            assertEquals(4, batch.rowIndex(1));
            assertNull(project.next());
        }
    }

    @Test
    @DisplayName("computed doubles land at the selected rows and keep their NULLs")
    void computesAtSelectedRows() {
        Expr twice = Expr.col("v").binary(BinaryOp.MULTIPLY, Expr.lit(2.0));
        Expr odd = Expr.col("v").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(1.5));
        try (VectorProject project = new VectorProject(new VectorFilter(new VectorScan(table()), odd),
                List.of("id", "twice"), List.of(Expr.col("id"), twice))) {
            project.open();
            VectorBatch batch = project.next();
            assertEquals(4, batch.selectedCount());
            for (int i = 0; i < batch.selectedCount(); i++) {
                int r = batch.rowIndex(i);
                Object expected = r == 3 ? null : r * 3.0;
                assertEquals(expected, batch.column(1).valueAt(r), "row " + r);
            }
        }
    }

    @Test
    @DisplayName("an expression with no kernel is refused when the operator is built")
    void refusesWithoutAKernel() {
        Expr flag = Expr.col("v").binary(BinaryOp.LESS, Expr.lit(1.0));
        assertThrows(UnsupportedOperationException.class,
                () -> new VectorProject(new VectorScan(table()), List.of("f"), List.of(flag)));
        assertThrows(IllegalArgumentException.class,
                () -> new VectorProject(new VectorScan(table()), List.of("a", "b"), List.of(Expr.col("id"))));
    }
}
