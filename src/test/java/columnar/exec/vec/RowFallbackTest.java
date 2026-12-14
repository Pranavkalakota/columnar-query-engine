package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.exec.agg.Aggregate;
import columnar.exec.row.BatchRow;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.RowEvaluator;
import columnar.expr.vec.BatchPredicate;
import columnar.expr.vec.PredicateCompiler;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RowFallbackTest {

    private static final Schema SCHEMA = Schema.of(Field.of("a", DataType.INT32), Field.of("b", DataType.INT64),
            Field.of("d", DataType.DATE), Field.of("s", DataType.VARCHAR));
    private static final String[] STRINGS = {"", "a", "m", "zz", "é"};

    /** Random rows; about one value in six is NULL. */
    private static VectorBatch batch(Random random, int rows) {
        VectorBatch batch = VectorBatch.allocate(SCHEMA, rows);
        for (int r = 0; r < rows; r++) {
            ((IntVector) batch.column(0)).set(r, random.nextInt(10));
            ((LongVector) batch.column(1)).set(r, random.nextInt(10));
            ((IntVector) batch.column(2)).set(r, 9000 + random.nextInt(5));
            ((StringVector) batch.column(3)).append(STRINGS[random.nextInt(STRINGS.length)]);
            if (random.nextInt(6) == 0) {
                batch.column(random.nextInt(4)).setNull(r);
            }
        }
        batch.setRowCount(rows);
        return batch;
    }

    private static Object eval(Expr expr, VectorBatch batch, int r) {
        BatchRow row = new BatchRow(batch);
        row.position(r);
        return new RowEvaluator(expr, SCHEMA).evaluate(row);
    }

    @Test
    @DisplayName("a conjunct with no kernel runs last, and keeps exactly the TRUE rows")
    void predicates() {
        Expr kernel = Expr.col("a").binary(BinaryOp.LESS, Expr.lit(8L));
        Expr noKernel = Expr.col("a").binary(BinaryOp.ADD, Expr.lit(1L)).binary(BinaryOp.EQUAL, Expr.col("b"))
                .binary(BinaryOp.OR, Expr.col("s").binary(BinaryOp.LESS, Expr.lit("m")));
        Expr both = noKernel.binary(BinaryOp.AND, kernel);
        List<BatchPredicate> chain = PredicateCompiler.compile(both, SCHEMA);
        assertEquals("RowPredicate", chain.get(1).getClass().getSimpleName());
        Random random = new Random(7L);
        for (int round = 0; round < 50; round++) {
            VectorBatch batch = batch(random, 1 + random.nextInt(60));
            int n = batch.rowCount();
            List<Integer> expected = new ArrayList<>();
            for (int r = 0; r < n; r++) {
                if (Boolean.TRUE.equals(eval(noKernel, batch, r))) {
                    expected.add(r);
                }
            }
            BatchPredicate fallback = chain.get(1);
            int[] out = new int[n];
            assertEquals(expected, prefix(out, fallback.selectAll(batch, n, out)));
            int[] odd = new int[n / 2];
            for (int i = 0; i < odd.length; i++) {
                odd[i] = 2 * i + 1;
            }
            List<Integer> oddExpected = expected.stream().filter(r -> r % 2 == 1).toList();
            assertEquals(oddExpected, prefix(out, fallback.selectFrom(batch, odd, odd.length, out)));
        }
    }

    private static List<Integer> prefix(int[] values, int n) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(values[i]);
        }
        return out;
    }

    @Test
    @DisplayName("a computed column of every type lands at its rows; unselected rows are NULL")
    void columns() {
        List<Expr> exprs = List.of(
                Expr.cases(List.of(Expr.when(Expr.col("a").binary(BinaryOp.GREATER, Expr.lit(4L)), Expr.col("a"))),
                        null),
                Expr.col("a").binary(BinaryOp.ADD, Expr.col("b")),
                Expr.cases(List.of(Expr.when(Expr.col("b").binary(BinaryOp.LESS, Expr.lit(5L)), Expr.col("d"))),
                        Expr.date("1970-01-02")),
                Expr.col("a").binary(BinaryOp.LESS, Expr.col("b")),
                Expr.cases(List.of(Expr.when(Expr.col("a").binary(BinaryOp.LESS, Expr.lit(5L)), Expr.col("s"))),
                        Expr.lit("big")));
        Random random = new Random(8L);
        for (int round = 0; round < 30; round++) {
            VectorBatch batch = batch(random, 1 + random.nextInt(40));
            int[] sel = random.ints(0, batch.rowCount()).distinct().limit(batch.rowCount() / 2 + 1).sorted().toArray();
            batch.select(sel, sel.length);
            for (Expr expr : exprs) {
                ColumnVector column = new RowColumns(new RowEvaluator(expr, SCHEMA)).compute(batch);
                for (int r = 0, i = 0; r < batch.rowCount(); r++) {
                    boolean selected = i < sel.length && sel[i] == r;
                    if (selected) {
                        i++;
                        Object expected = eval(expr, batch, r);
                        if (expected != null && expr.type(SCHEMA) == DataType.DATE) {
                            expected = LocalDate.ofEpochDay((Integer) expected);
                        }
                        assertEquals(expected, column.valueAt(r), expr + " at row " + r);
                    } else {
                        assertNull(column.valueAt(r), "row " + r + " was not selected");
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("aggregates with no kernel match the row engine at any batch size")
    void aggregates() {
        Random random = new Random(9L);
        List<VectorBatch> batches = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            batches.add(batch(random, 50));
        }
        InMemoryTable table = InMemoryTable.of(SCHEMA, batches);
        List<Aggregate> aggregates = List.of(Aggregate.min(Expr.col("s"), "mn"), Aggregate.max(Expr.col("s"), "mx"),
                Aggregate.count(Expr.col("a").binary(BinaryOp.LESS, Expr.col("b")), "c"),
                Aggregate.max(Expr.col("a").binary(BinaryOp.LESS, Expr.col("b")), "anyLess"),
                Aggregate.avg(Expr.col("a").binary(BinaryOp.ADD, Expr.col("b")), "avg"));
        for (List<String> keys : List.of(List.<String>of(), List.of("d"), List.of("s"))) {
            Plan plan = Plan.scan(table).filter(Expr.col("a").binary(BinaryOp.NOT_EQUAL, Expr.col("b")))
                    .aggregate(keys, aggregates);
            List<String> expected = sorted(new Engine().execute(plan, ExecConfig.rowTuned()).rows());
            for (int size : new int[] {1, 7, 1024}) {
                assertEquals(expected, sorted(new Engine().execute(plan, ExecConfig.vector().batchSize(size)).rows()),
                        keys + " at batch " + size);
            }
        }
    }

    private static List<String> sorted(List<List<Object>> rows) {
        return rows.stream().map(Object::toString).sorted().toList();
    }
}
