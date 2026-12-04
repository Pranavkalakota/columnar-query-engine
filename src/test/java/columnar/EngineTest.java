package columnar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.exec.agg.Aggregate;
import columnar.exec.row.BoxedRowScan;
import columnar.exec.row.RowScan;
import columnar.exec.row.RowSelect;
import columnar.exec.row.RowProject;
import columnar.exec.sort.SortKey;
import columnar.exec.vec.VectorAggregate;
import columnar.exec.vec.VectorGroupedAggregate;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class EngineTest {

    private static final Schema SCHEMA = Schema.of(Field.of("id", DataType.INT64),
            Field.of("v", DataType.DOUBLE), Field.of("s", DataType.VARCHAR), Field.of("d", DataType.DATE));

    private static InMemoryTable table(int rows, int batchSize) {
        List<VectorBatch> batches = new ArrayList<>();
        for (int start = 0; start < rows; start += batchSize) {
            int size = Math.min(batchSize, rows - start);
            VectorBatch batch = VectorBatch.allocate(SCHEMA, batchSize);
            for (int r = 0; r < size; r++) {
                long id = start + r;
                ((LongVector) batch.column(0)).set(r, id);
                if (id % 4 == 0) {
                    batch.column(1).setNull(r);
                } else {
                    ((DoubleVector) batch.column(1)).set(r, id / 2.0);
                }
                ((StringVector) batch.column(2)).append(id % 2 == 0 ? "even" : "odd");
                ((columnar.vector.IntVector) batch.column(3)).set(r, (int) id);
            }
            batch.setRowCount(size);
            batches.add(batch);
        }
        return InMemoryTable.of(SCHEMA, batches);
    }

    @Test
    @DisplayName("every engine returns the same rows, with the same names, at every batch size")
    void enginesAgree() {
        InMemoryTable table = table(25, 4);
        Plan plan = Plan.scan(table)
                .filter(Expr.col("v").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(3.0)))
                .project(List.of("id", "twice", "s", "d"), List.of(Expr.col("id"),
                        Expr.col("v").binary(BinaryOp.MULTIPLY, Expr.lit(2.0)), Expr.col("s"), Expr.col("d")))
                .sort(SortKey.desc("id"))
                .limit(4);
        List<List<Object>> expected = List.of(
                Arrays.asList(23L, 23.0, "odd", LocalDate.ofEpochDay(23)),
                Arrays.asList(22L, 22.0, "even", LocalDate.ofEpochDay(22)),
                Arrays.asList(21L, 21.0, "odd", LocalDate.ofEpochDay(21)),
                Arrays.asList(19L, 19.0, "odd", LocalDate.ofEpochDay(19)));
        Engine engine = new Engine();
        for (EngineKind kind : EngineKind.values()) {
            for (int batchSize : new int[] {1, 3, 4, 5, 1024}) {
                QueryResult result = engine.execute(plan, ExecConfig.of(kind).batchSize(batchSize));
                assertEquals(List.of("id", "twice", "s", "d"), result.columnNames(), kind + " names");
                assertEquals(expected, result.rows(), kind + " at batch " + batchSize);
            }
        }
    }

    @Test
    @DisplayName("ungrouped and grouped aggregates pick their own operators")
    void aggregates() {
        InMemoryTable table = table(10, 3);
        Engine engine = new Engine();
        Plan ungrouped = Plan.scan(table).aggregate(List.of(), List.of(Aggregate.countStar("n")));
        Plan grouped = Plan.scan(table).aggregate(List.of("s"), List.of(Aggregate.countStar("n")));
        assertInstanceOf(VectorAggregate.class, engine.compileVector(ungrouped, ExecConfig.vector()));
        assertInstanceOf(VectorGroupedAggregate.class, engine.compileVector(grouped, ExecConfig.vector()));
        for (EngineKind kind : EngineKind.values()) {
            assertEquals(List.of(List.of(10L)), engine.execute(ungrouped, ExecConfig.of(kind)).rows());
            assertEquals(2, engine.execute(grouped, ExecConfig.of(kind)).rowCount());
        }
    }

    @Test
    @DisplayName("the row engines differ only in their scan, and a pure column pick does not box")
    void rowOperators() {
        InMemoryTable table = table(5, 5);
        Engine engine = new Engine();
        assertInstanceOf(BoxedRowScan.class, engine.compileRow(Plan.scan(table), ExecConfig.rowBoxed()));
        assertInstanceOf(RowScan.class, engine.compileRow(Plan.scan(table), ExecConfig.rowTuned()));
        assertInstanceOf(RowSelect.class, engine.compileRow(Plan.scan(table, "s", "id"), ExecConfig.rowTuned()));
        assertInstanceOf(RowProject.class, engine.compileRow(Plan.scan(table).project(List.of("x"),
                List.of(Expr.col("v").binary(BinaryOp.ADD, Expr.lit(1.0)))), ExecConfig.rowTuned()));
    }

    @Test
    @DisplayName("an engine compiles only its own kind, and refuses more than one thread")
    void refuses() {
        Plan plan = Plan.scan(table(3, 3));
        Engine engine = new Engine();
        assertThrows(IllegalArgumentException.class, () -> engine.compileRow(plan, ExecConfig.vector()));
        assertThrows(IllegalArgumentException.class, () -> engine.compileVector(plan, ExecConfig.rowTuned()));
        for (EngineKind kind : EngineKind.values()) {
            assertThrows(UnsupportedOperationException.class,
                    () -> engine.execute(plan, ExecConfig.of(kind).threads(2)));
        }
    }

    @Test
    @DisplayName("an empty table scans to no rows on every engine")
    void emptyTable() {
        InMemoryTable empty = InMemoryTable.of(SCHEMA, List.of());
        Engine engine = new Engine();
        for (EngineKind kind : EngineKind.values()) {
            assertEquals(0, engine.execute(Plan.scan(empty), ExecConfig.of(kind).batchSize(7)).rowCount());
        }
    }
}
