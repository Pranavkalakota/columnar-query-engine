package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.exec.agg.Aggregate;
import columnar.exec.row.BatchRow;
import columnar.expr.BinaryOp;
import columnar.expr.DecimalScales;
import columnar.expr.Expr;
import columnar.expr.RowEvaluator;
import columnar.expr.vec.BatchPredicate;
import columnar.expr.vec.DoubleCompiler;
import columnar.expr.vec.DoubleKernel;
import columnar.expr.vec.LongCompiler;
import columnar.expr.vec.LongKernel;
import columnar.expr.vec.PredicateCompiler;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DecimalKernelTest {

    private static final Schema S = Schema.of(Field.decimal("x", 2), Field.decimal("z", 4),
            Field.of("i", DataType.INT32));

    private static Expr col(String name) {
        return Expr.col(name);
    }

    private static Expr aligned(Expr e) {
        return DecimalScales.align(e, S);
    }

    /** About one value in five is NULL. */
    private static VectorBatch batch(Random random, int rows, long range) {
        VectorBatch batch = VectorBatch.allocate(S, rows);
        for (int r = 0; r < rows; r++) {
            ((LongVector) batch.column(0)).set(r, random.nextLong(-range, range));
            ((LongVector) batch.column(1)).set(r, random.nextLong(-range, range));
            ((IntVector) batch.column(2)).set(r, random.nextInt(-50, 50));
            if (random.nextInt(5) == 0) {
                batch.column(random.nextInt(3)).setNull(r);
            }
        }
        batch.setRowCount(rows);
        return batch;
    }

    private static Object row(Expr e, VectorBatch batch, int r) {
        BatchRow row = new BatchRow(batch);
        row.position(r);
        return new RowEvaluator(e, S).evaluate(row);
    }

    @Test
    @DisplayName("DECIMAL filters, projections and folds get kernels, not the row fallback")
    void kernelsAreChosen() {
        Expr filter = aligned(col("x").binary(BinaryOp.GREATER, Expr.decimal("2.5"))
                .binary(BinaryOp.AND, col("x").binary(BinaryOp.NOT_EQUAL, Expr.lit(3L))));
        List<BatchPredicate> chain = PredicateCompiler.compile(filter, S);
        assertEquals(List.of("LongRange", "LongRange"),
                chain.stream().map(p -> p.getClass().getSimpleName()).toList());
        assertTrue(DoubleCompiler.supports(aligned(col("x").binary(BinaryOp.DIVIDE, col("z"))), S));
        assertDoesNotThrow(() -> LongCompiler.compile(aligned(col("x").binary(BinaryOp.MULTIPLY, col("i"))
                .binary(BinaryOp.ADD, col("z")).negate()), S));
        Expr product = aligned(col("x").binary(BinaryOp.MULTIPLY, col("z")));
        assertEquals("LongSums", GroupFolder.kernelFor(Aggregate.sum(product, "s"), S).getClass().getSimpleName());
        assertEquals("IntegerSums", GroupFolder.kernelFor(Aggregate.avg(col("x"), "a"), S).getClass().getSimpleName());
        assertEquals("Extremes", GroupFolder.kernelFor(Aggregate.max(col("z"), "m"), S).getClass().getSimpleName());
    }

    @Test
    @DisplayName("kernels agree with the row evaluator, with NULLs and selections")
    void matchesRows() {
        List<Expr> longs = List.of(col("x").binary(BinaryOp.ADD, col("z")),
                col("x").binary(BinaryOp.MULTIPLY, col("z")).binary(BinaryOp.SUBTRACT, col("i")),
                col("i").binary(BinaryOp.MULTIPLY, Expr.decimal("1.5")).negate());
        List<Expr> doubles = List.of(col("x").binary(BinaryOp.DIVIDE, col("z")),
                col("x").binary(BinaryOp.ADD, Expr.lit(0.25)));
        List<Expr> filters = List.of(col("x").binary(BinaryOp.LESS, Expr.decimal("-0.50")),
                col("x").binary(BinaryOp.EQUAL, col("x")).binary(BinaryOp.AND,
                        col("z").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(0L))),
                col("z").binary(BinaryOp.NOT_EQUAL, Expr.decimal("0.0003")));
        Random random = new Random(23L);
        for (int round = 0; round < 40; round++) {
            VectorBatch batch = batch(random, 1 + random.nextInt(80), round % 2 == 0 ? 6 : 1_000_000);
            int n = batch.rowCount();
            int[] sel = random.nextBoolean() ? null : java.util.stream.IntStream.range(0, n)
                    .filter(r -> r % 3 != 1).toArray();
            int count = sel == null ? n : sel.length;
            for (Expr e : longs) {
                Expr a = aligned(e);
                long[] out = new long[count];
                boolean[] valid = new boolean[count];
                boolean all = LongCompiler.compile(a, S).evaluate(batch, sel, count, out, valid);
                for (int i = 0; i < count; i++) {
                    Object expected = row(a, batch, sel == null ? i : sel[i]);
                    assertEquals(expected, all || valid[i] ? out[i] : null, e.toString());
                }
            }
            for (Expr e : doubles) {
                Expr a = aligned(e);
                DoubleKernel kernel = DoubleCompiler.compile(a, S);
                double[] out = new double[count];
                boolean[] valid = new boolean[count];
                boolean all = kernel.evaluate(batch, sel, count, out, valid);
                for (int i = 0; i < count; i++) {
                    Object expected = row(a, batch, sel == null ? i : sel[i]);
                    assertEquals(expected, all || valid[i] ? out[i] : null, e.toString());
                }
            }
            for (Expr e : filters) {
                Expr a = aligned(e);
                List<Integer> expected = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    int r = sel == null ? i : sel[i];
                    if (Boolean.TRUE.equals(row(a, batch, r))) {
                        expected.add(r);
                    }
                }
                assertEquals(expected, select(PredicateCompiler.compile(a, S), batch, sel, count), e.toString());
            }
        }
    }

    private static List<Integer> select(List<BatchPredicate> chain, VectorBatch batch, int[] sel, int n) {
        int[] rows = sel;
        for (BatchPredicate p : chain) {
            int[] out = new int[batch.rowCount()];
            n = rows == null ? p.selectAll(batch, n, out) : p.selectFrom(batch, rows, n, out);
            rows = java.util.Arrays.copyOf(out, n);
        }
        List<Integer> kept = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            kept.add(rows == null ? i : rows[i]);
        }
        return kept;
    }

    @Test
    @DisplayName("overflow on a real row throws, but junk under a NULL does not")
    void overflowOnlyOnValidRows() {
        VectorBatch batch = VectorBatch.allocate(S, 2);
        ((LongVector) batch.column(0)).set(0, 3);
        ((LongVector) batch.column(1)).set(0, 4);
        ((LongVector) batch.column(0)).set(1, Long.MAX_VALUE / 2);
        ((LongVector) batch.column(1)).set(1, Long.MAX_VALUE / 2);
        batch.column(1).setNull(1);
        batch.setRowCount(2);
        for (BinaryOp op : new BinaryOp[] {BinaryOp.MULTIPLY, BinaryOp.ADD}) {
            LongKernel kernel = LongCompiler.compile(aligned(col("x").binary(op, col("x"))
                    .binary(op, col("z"))), S);
            long[] out = new long[2];
            boolean[] valid = new boolean[2];
            assertThrows(ArithmeticException.class, () -> kernel.evaluate(batch, null, 2, out, valid), op.name());
            assertDoesNotThrow(() -> kernel.evaluate(batch, new int[] {0}, 1, out, valid), op.name());
        }
        batch.column(0).setNull(1);
        LongKernel kernel = LongCompiler.compile(col("x").binary(BinaryOp.MULTIPLY, col("x")), S);
        assertDoesNotThrow(() -> kernel.evaluate(batch, null, 2, new long[2], new boolean[2]));
    }
}
