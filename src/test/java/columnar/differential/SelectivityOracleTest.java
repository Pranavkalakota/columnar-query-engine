package columnar.differential;

import static columnar.differential.OracleAssertions.assertMatches;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.exec.agg.Aggregate;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Selectivity, NULL patterns and empty batches, pinned to DuckDB. */
class SelectivityOracleTest {

    private static final Schema SCHEMA = Schema.of(Field.of("p", DataType.INT32), Field.of("blk", DataType.INT32),
            Field.of("x", DataType.DOUBLE), Field.of("n", DataType.DOUBLE), Field.of("alt", DataType.DOUBLE));
    private static final int ROWS = 10_000;

    private static DuckDbOracle oracle;
    private static InMemoryTable table;

    /** p cycles 0-99; blk is 0 every third 1000 rows. */
    @BeforeAll
    static void load() {
        List<VectorBatch> batches = new ArrayList<>();
        List<String> tuples = new ArrayList<>();
        for (int start = 0; start < ROWS; start += 1000) {
            VectorBatch batch = VectorBatch.allocate(SCHEMA, 1000);
            for (int r = 0; r < 1000; r++) {
                int row = start + r;
                int blk = (row / 1000) % 3;
                ((IntVector) batch.column(0)).set(r, row % 100);
                ((IntVector) batch.column(1)).set(r, blk);
                ((DoubleVector) batch.column(2)).set(r, row * 0.25);
                batch.column(3).setNull(r);
                boolean odd = row % 2 == 1;
                if (odd) {
                    batch.column(4).setNull(r);
                } else {
                    ((DoubleVector) batch.column(4)).set(r, row * 0.5);
                }
                tuples.add("(" + (row % 100) + ", " + blk + ", " + row * 0.25 + ", NULL, "
                        + (odd ? "NULL" : Double.toString(row * 0.5)) + ")");
            }
            batch.setRowCount(1000);
            batches.add(batch);
        }
        table = InMemoryTable.of(SCHEMA, batches);
        oracle = DuckDbOracle.inMemory();
        oracle.execute("CREATE TABLE t (p INTEGER, blk INTEGER, x DOUBLE, n DOUBLE, alt DOUBLE)");
        StringJoiner values = new StringJoiner(", ");
        tuples.forEach(values::add);
        oracle.execute("INSERT INTO t VALUES " + values);
    }

    @AfterAll
    static void close() {
        oracle.close();
    }

    private static void allEngines(String sql, Plan plan) {
        ResultTable expected = oracle.query(sql);
        for (EngineKind kind : EngineKind.values()) {
            for (int size : new int[] {7, 1000, 1024}) {
                assertMatches(expected, new Engine().execute(plan, ExecConfig.of(kind).batchSize(size)), true,
                        kind + " batch " + size + ": " + sql);
            }
        }
    }

    private static Expr cmp(String column, BinaryOp op, long value) {
        return Expr.col(column).binary(op, Expr.lit(value));
    }

    @Test
    @DisplayName("0%, 1%, 50% and 100% filters, then a projection, then aggregates")
    void selectivities() {
        for (int cut : new int[] {0, 1, 50, 100}) {
            Plan plan = Plan.scan(table).filter(cmp("p", BinaryOp.LESS, cut))
                    .project(List.of("twice"), List.of(Expr.col("x").binary(BinaryOp.MULTIPLY, Expr.lit(2.0))))
                    .aggregate(List.of(), List.of(Aggregate.countStar("c"), Aggregate.sum(Expr.col("twice"), "s")));
            allEngines("SELECT count(*) AS c, sum(x * 2.0) AS s FROM t WHERE p < " + cut, plan);
        }
    }

    @Test
    @DisplayName("chained filters narrow each other's selection")
    void chainedFilters() {
        Plan plan = Plan.scan(table).filter(cmp("p", BinaryOp.GREATER_OR_EQUAL, 10))
                .filter(cmp("p", BinaryOp.LESS, 60)).filter(cmp("blk", BinaryOp.GREATER_OR_EQUAL, 1))
                .aggregate(List.of(), List.of(Aggregate.countStar("c"), Aggregate.max(Expr.col("x"), "m")));
        allEngines("SELECT count(*) AS c, max(x) AS m FROM t WHERE p >= 10 AND p < 60 AND blk >= 1", plan);
    }

    @Test
    @DisplayName("an all-NULL column counts zero, sums NULL, and filters out every row")
    void allNullColumn() {
        allEngines("SELECT count(n) AS c, sum(n) AS s, min(n) AS m, count(*) AS rows_ FROM t",
                Plan.scan(table).aggregate(List.of(), List.of(Aggregate.count(Expr.col("n"), "c"),
                        Aggregate.sum(Expr.col("n"), "s"), Aggregate.min(Expr.col("n"), "m"),
                        Aggregate.countStar("rows_"))));
        allEngines("SELECT count(*) AS c FROM t WHERE n < 5",
                Plan.scan(table).filter(Expr.col("n").binary(BinaryOp.LESS, Expr.lit(5.0)))
                        .aggregate(List.of(), List.of(Aggregate.countStar("c"))));
        allEngines("SELECT count(*) AS c FROM t WHERE n IS NULL",
                Plan.scan(table).filter(Expr.col("n").isNull()).aggregate(List.of(), List.of(Aggregate.countStar("c"))));
    }

    @Test
    @DisplayName("alternating NULLs: skipped by aggregates, carried through arithmetic")
    void alternatingNulls() {
        Plan plan = Plan.scan(table)
                .project(List.of("alt", "doubled"), List.of(Expr.col("alt"),
                        Expr.col("alt").binary(BinaryOp.MULTIPLY, Expr.lit(2.0))))
                .aggregate(List.of(), List.of(Aggregate.count(Expr.col("alt"), "c"),
                        Aggregate.sum(Expr.col("doubled"), "s"), Aggregate.avg(Expr.col("alt"), "a")));
        allEngines("SELECT count(alt) AS c, sum(alt * 2.0) AS s, avg(alt) AS a FROM t", plan);
        allEngines("SELECT count(*) AS c FROM t WHERE alt >= 0",
                Plan.scan(table).filter(Expr.col("alt").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(0.0)))
                        .aggregate(List.of(), List.of(Aggregate.countStar("c"))));
    }

    @Test
    @DisplayName("whole batches rejected mid-stream, the first among them, end nothing early")
    void emptyBatchesMidStream() {
        Plan plan = Plan.scan(table).filter(cmp("blk", BinaryOp.GREATER_OR_EQUAL, 1))
                .aggregate(List.of(), List.of(Aggregate.countStar("c"), Aggregate.sum(Expr.col("x"), "s"),
                        Aggregate.max(Expr.col("p"), "m")));
        allEngines("SELECT count(*) AS c, sum(x) AS s, max(p) AS m FROM t WHERE blk >= 1", plan);
    }
}
