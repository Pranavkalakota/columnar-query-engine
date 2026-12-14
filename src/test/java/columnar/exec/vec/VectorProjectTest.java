package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.exec.row.Row;
import columnar.exec.row.RowFilter;
import columnar.exec.row.RowProject;
import columnar.exec.row.RowScan;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VectorProjectTest {

    private static final Schema SCHEMA = Schema.of(Field.of("day", DataType.DATE),
            Field.of("price", DataType.DOUBLE), Field.of("disc", DataType.DOUBLE), Field.of("tag", DataType.VARCHAR));

    private static InMemoryTable table(Random random, int rows, int batchSize) {
        List<VectorBatch> batches = new ArrayList<>();
        for (int start = 0; start < rows; start += batchSize) {
            int size = Math.min(batchSize, rows - start);
            VectorBatch batch = VectorBatch.allocate(SCHEMA, batchSize);
            for (int r = 0; r < size; r++) {
                ((IntVector) batch.column(0)).set(r, 8000 + random.nextInt(100));
                ((DoubleVector) batch.column(1)).set(r, random.nextInt(10_000) / 100.0);
                ((DoubleVector) batch.column(2)).set(r, random.nextInt(10) / 100.0);
                ((StringVector) batch.column(3)).append("t" + random.nextInt(5));
                if (random.nextInt(8) == 0) {
                    batch.column(1 + random.nextInt(2)).setNull(r);
                }
            }
            batch.setRowCount(size);
            batches.add(batch);
        }
        return InMemoryTable.of(SCHEMA, batches);
    }

    private static final List<String> NAMES = List.of("tag", "charge", "day");

    private static List<Expr> expressions() {
        return List.of(Expr.col("tag"),
                Expr.col("price").binary(BinaryOp.MULTIPLY, Expr.lit(1.0).binary(BinaryOp.SUBTRACT, Expr.col("disc"))),
                Expr.col("day"));
    }

    private static Expr early() {
        return Expr.col("day").binary(BinaryOp.LESS, Expr.date("1992-01-30"));
    }

    @Test
    @DisplayName("projects the same rows and values as the row engine, behind a filter")
    void matchesRowProject() {
        for (int trial = 0; trial < 50; trial++) {
            InMemoryTable table = table(new Random(trial), 1 + trial * 37, 1 + trial % 64);
            List<List<Object>> expected = new ArrayList<>();
            try (RowProject op = new RowProject(new RowFilter(new RowScan(table), early()), NAMES, expressions())) {
                op.open();
                Row row;
                while ((row = op.next()) != null) {
                    expected.add(java.util.Arrays.asList(row.get(0), row.get(1), row.get(2)));
                }
            }
            List<List<Object>> actual = new ArrayList<>();
            try (VectorProject op = new VectorProject(new VectorFilter(new VectorScan(table), early()), NAMES,
                    expressions())) {
                op.open();
                VectorBatch batch;
                while ((batch = op.next()) != null) {
                    for (int i = 0; i < batch.selectedCount(); i++) {
                        int r = batch.rowIndex(i);
                        actual.add(java.util.Arrays.asList(batch.column(0).valueAt(r), batch.column(1).valueAt(r),
                                batch.column(2).valueAt(r)));
                    }
                }
            }
            assertEquals(expected, actual, "trial " + trial);
        }
    }

    @Test
    @DisplayName("a passed-through column is the same vector, not a copy")
    void passThroughIsZeroCopy() {
        InMemoryTable table = table(new Random(1L), 10, 10);
        try (VectorProject op = new VectorProject(new VectorScan(table), List.of("t"), List.of(Expr.col("tag")))) {
            op.open();
            assertSame(table.batch(0).column(3), op.next().column(0));
            assertEquals(List.of("t"), op.schema().names());
        }
    }

    @Test
    @DisplayName("computed columns other than doubles are evaluated row by row")
    void fallsBackWithoutKernel() {
        InMemoryTable table = table(new Random(2L), 4, 4);
        Expr comparison = Expr.col("price").binary(BinaryOp.LESS, Expr.lit(1.0));
        Plan plan = Plan.scan(table).project(List.of("c"), List.of(comparison));
        assertEquals(new Engine().execute(plan, ExecConfig.rowTuned()).rows(),
                new Engine().execute(plan, ExecConfig.vector()).rows());
        assertThrows(IllegalArgumentException.class,
                () -> new VectorProject(new VectorScan(table), List.of("a", "b"), List.of(Expr.col("tag"))));
    }
}
