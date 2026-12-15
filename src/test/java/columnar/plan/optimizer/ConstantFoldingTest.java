package columnar.plan.optimizer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.exec.agg.Aggregate;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConstantFoldingTest {

    private static final Expr X = Expr.col("x").binary(BinaryOp.GREATER, Expr.lit(1));
    private static final Expr NULL_BOOL = Expr.nul(DataType.BOOLEAN);

    private static Expr fold(Expr e) {
        return ConstantFolding.fold(e);
    }

    @Test
    void arithmeticFolds() {
        assertEquals(Expr.lit(7L), fold(Expr.lit(1).binary(BinaryOp.ADD, Expr.lit(2).binary(BinaryOp.MULTIPLY, Expr.lit(3)))));
        assertEquals(Expr.col("x").binary(BinaryOp.ADD, Expr.lit(5L)),
                fold(Expr.col("x").binary(BinaryOp.ADD, Expr.lit(2).binary(BinaryOp.ADD, Expr.lit(3)))));
    }

    @Test
    void nullPropagates() {
        assertEquals(Expr.nul(DataType.INT64), fold(Expr.nul(DataType.INT64).binary(BinaryOp.ADD, Expr.lit(1))));
        assertEquals(NULL_BOOL, fold(Expr.lit(1).binary(BinaryOp.EQUAL, Expr.nul(DataType.INT64))));
        assertEquals(Expr.lit(false), fold(NULL_BOOL.binary(BinaryOp.AND, Expr.lit(false))));
        assertEquals(NULL_BOOL, fold(NULL_BOOL.binary(BinaryOp.AND, Expr.lit(true))));
        assertEquals(Expr.lit(true), fold(NULL_BOOL.binary(BinaryOp.OR, Expr.lit(true))));
    }

    @Test
    void booleansSimplifyAroundColumns() {
        assertEquals(X, fold(X.binary(BinaryOp.AND, Expr.lit(true))));
        assertEquals(Expr.lit(false), fold(Expr.lit(false).binary(BinaryOp.AND, X)));
        assertEquals(Expr.lit(true), fold(X.binary(BinaryOp.OR, Expr.lit(1).binary(BinaryOp.LESS, Expr.lit(2)))));
        assertEquals(X, fold(Expr.lit(false).binary(BinaryOp.OR, X)));
        Expr unknown = X.binary(BinaryOp.AND, NULL_BOOL);
        assertEquals(unknown, fold(unknown));
    }

    @Test
    void divisionByZeroIsAValueNotAnError() {
        assertEquals(Expr.lit(Double.POSITIVE_INFINITY), fold(Expr.lit(1).binary(BinaryOp.DIVIDE, Expr.lit(0))));
    }

    @Test
    void overflowStaysForRunTime() {
        Expr overflow = Expr.lit(Long.MIN_VALUE).negate();
        assertSame(Expr.Unary.class, fold(overflow).getClass());
    }

    @Test
    void trueFilterDisappears() {
        Plan scan = Plan.scan(InMemoryTable.of(Schema.of(Field.of("x", DataType.INT64)), List.of()));
        assertSame(scan, new ConstantFolding().apply(scan.filter(Expr.lit(2).binary(BinaryOp.GREATER, Expr.lit(1)))));
    }

    @Test
    void nullFilterKeepsNothing() {
        InMemoryTable table = InMemoryTable.of(Schema.of(Field.of("x", DataType.INT64)), List.of());
        Plan plan = Plan.scan(table).filter(Expr.lit(1).binary(BinaryOp.EQUAL, Expr.nul(DataType.INT64)));
        Plan.Scan empty = (Plan.Scan) new ConstantFolding().apply(plan);
        assertEquals(0, empty.table().rowCount());
        assertEquals(table.schema().names(), empty.schema().names());
    }

    @Test
    void falseFilterReadsZeroBytes(@TempDir Path dir) throws IOException {
        Schema schema = Schema.of(Field.of("v", DataType.INT64));
        VectorBatch batch = VectorBatch.allocate(schema, 500);
        for (int r = 0; r < 500; r++) {
            ((LongVector) batch.column(0)).set(r, r);
        }
        batch.setRowCount(500);
        Path path = dir.resolve("t.cqf");
        ColFileWriter.write(path, schema, List.of(batch), 100);
        try (ColFileReader file = ColFileReader.open(path)) {
            Plan plan = Plan.scan(file).filter(Expr.lit(1).binary(BinaryOp.EQUAL, Expr.lit(0)))
                    .aggregate(List.of(), List.of(Aggregate.countStar("n")));
            assertEquals(List.of(List.of(0L)), new Engine().execute(plan, ExecConfig.vector()).rows());
            assertEquals(0, file.chunkBytesRead());
            assertEquals(List.of(List.of(0L)), new Engine().execute(plan, ExecConfig.vector().rule("fold", false)).rows());
            assertTrue(file.chunkBytesRead() > 0);
        }
    }
}
