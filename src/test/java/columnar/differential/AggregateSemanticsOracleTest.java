package columnar.differential;

import static columnar.differential.OracleAssertions.assertMatches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.StringJoiner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Aggregates pinned to DuckDB: NULLs, NaN, wide sums, strings. */
class AggregateSemanticsOracleTest {

    private static final Schema SCHEMA = Schema.of(Field.of("id", DataType.INT64), Field.of("g", DataType.VARCHAR),
            Field.of("i", DataType.INT32), Field.of("l", DataType.INT64), Field.of("dt", DataType.DATE),
            Field.of("x", DataType.DOUBLE), Field.of("y", DataType.DOUBLE), Field.of("s", DataType.VARCHAR));
    private static final double[] SPECIAL = {Double.NaN, -0.0, 0.0, 1.5, -2.25,
        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    private static final String[] STRINGS = {"", "a", "ab", "Z", "é", "～", "😀"};
    private static final int ROWS = 400;

    private static DuckDbOracle oracle;
    private static InMemoryTable table;

    @BeforeAll
    static void load() {
        Random random = new Random(20261204L);
        VectorBatch batch = VectorBatch.allocate(SCHEMA, ROWS);
        StringJoiner sql = new StringJoiner(",\n");
        for (int r = 0; r < ROWS; r++) {
            int at = r;
            StringJoiner row = new StringJoiner(", ", "(", ")");
            ((LongVector) batch.column(0)).set(r, r);
            row.add(Integer.toString(r));
            row.add(string(batch, 1, r, random.nextInt(8) == 0 ? null : "ABC".substring(r % 3, r % 3 + 1)));
            int i = 2_000_000_000 + random.nextInt(100_000_000);
            row.add(value(batch, 2, r, random.nextInt(7) == 0, () -> ((IntVector) batch.column(2)).set(at, i),
                    Integer.toString(i)));
            long l = random.nextInt(1_000_000) - 500_000;
            row.add(value(batch, 3, r, random.nextInt(7) == 0, () -> ((LongVector) batch.column(3)).set(at, l),
                    Long.toString(l)));
            int day = random.nextInt(40_000) - 15_000;
            row.add(value(batch, 4, r, random.nextInt(9) == 0, () -> ((IntVector) batch.column(4)).set(at, day),
                    "DATE '" + LocalDate.ofEpochDay(day) + "'"));
            double x = SPECIAL[random.nextInt(SPECIAL.length)];
            row.add(value(batch, 5, r, random.nextInt(8) == 0, () -> ((DoubleVector) batch.column(5)).set(at, x),
                    "'" + x + "'::DOUBLE"));
            double y = random.nextInt(100_000) / 100.0;
            row.add(value(batch, 6, r, random.nextInt(8) == 0, () -> ((DoubleVector) batch.column(6)).set(at, y),
                    Double.toString(y)));
            row.add(string(batch, 7, r, random.nextInt(8) == 0 ? null : STRINGS[random.nextInt(STRINGS.length)]));
            sql.add(row.toString());
        }
        batch.setRowCount(ROWS);
        table = InMemoryTable.of(SCHEMA, List.of(batch));
        oracle = DuckDbOracle.inMemory();
        oracle.execute("CREATE TABLE t (id BIGINT, g VARCHAR, i INTEGER, l BIGINT, dt DATE, x DOUBLE, y DOUBLE,"
                + " s VARCHAR)");
        oracle.execute("INSERT INTO t VALUES " + sql);
    }

    @AfterAll
    static void close() {
        oracle.close();
    }

    private static String value(VectorBatch batch, int column, int r, boolean isNull, Runnable set, String sql) {
        if (isNull) {
            batch.column(column).setNull(r);
            return "NULL";
        }
        set.run();
        return sql;
    }

    private static String string(VectorBatch batch, int column, int r, String value) {
        StringVector strings = (StringVector) batch.column(column);
        if (value == null) {
            strings.appendNull();
            return "NULL";
        }
        strings.append(value);
        return "'" + value + "'";
    }

    private static final String NUMERIC_SQL = "count(i) AS ci, count(s) AS cs, count(x) AS cx, sum(i) AS si,"
            + " sum(l) AS sl, avg(i) AS ai, avg(l) AS al, sum(y) AS sy, avg(y) AS ay, min(i) AS mi, max(i) AS xi,"
            + " min(l) AS ml, max(l) AS xl, min(dt) AS md, max(dt) AS xd, min(x) AS mx, max(x) AS xx";

    private static List<Aggregate> numeric() {
        return List.of(Aggregate.count(Expr.col("i"), "ci"), Aggregate.count(Expr.col("s"), "cs"),
                Aggregate.count(Expr.col("x"), "cx"), Aggregate.sum(Expr.col("i"), "si"),
                Aggregate.sum(Expr.col("l"), "sl"), Aggregate.avg(Expr.col("i"), "ai"),
                Aggregate.avg(Expr.col("l"), "al"), Aggregate.sum(Expr.col("y"), "sy"),
                Aggregate.avg(Expr.col("y"), "ay"), Aggregate.min(Expr.col("i"), "mi"),
                Aggregate.max(Expr.col("i"), "xi"), Aggregate.min(Expr.col("l"), "ml"),
                Aggregate.max(Expr.col("l"), "xl"), Aggregate.min(Expr.col("dt"), "md"),
                Aggregate.max(Expr.col("dt"), "xd"), Aggregate.min(Expr.col("x"), "mx"),
                Aggregate.max(Expr.col("x"), "xx"));
    }

    private static void allEngines(String sql, Plan plan, boolean ordered, List<EngineKind> kinds) {
        ResultTable expected = oracle.query(sql);
        for (EngineKind kind : kinds) {
            for (int size : new int[] {1, 7, 1024}) {
                assertMatches(expected, new Engine().execute(plan, ExecConfig.of(kind).batchSize(size)), ordered,
                        kind + " batch " + size + ": " + sql);
            }
        }
    }

    @Test
    @DisplayName("ungrouped COUNT, SUM, AVG, MIN and MAX match DuckDB on every engine")
    void ungrouped() {
        allEngines("SELECT " + NUMERIC_SQL + " FROM t", Plan.scan(table).aggregate(List.of(), numeric()), true,
                List.of(EngineKind.values()));
    }

    @Test
    @DisplayName("grouped, with a NULL group, they match DuckDB on every engine")
    void grouped() {
        allEngines("SELECT g, " + NUMERIC_SQL + " FROM t GROUP BY g",
                Plan.scan(table).aggregate(List.of("g"), numeric()), false, List.of(EngineKind.values()));
    }

    @Test
    @DisplayName("over no rows: one row of NULLs and zeros ungrouped, no rows grouped")
    void emptyInput() {
        Expr none = Expr.col("i").binary(BinaryOp.LESS, Expr.lit(0L));
        allEngines("SELECT " + NUMERIC_SQL + " FROM t WHERE i < 0",
                Plan.scan(table).filter(none).aggregate(List.of(), numeric()), true, List.of(EngineKind.values()));
        allEngines("SELECT g, " + NUMERIC_SQL + " FROM t WHERE i < 0 GROUP BY g",
                Plan.scan(table).filter(none).aggregate(List.of("g"), numeric()), false, List.of(EngineKind.values()));
    }

    @Test
    @DisplayName("string MIN and MAX use code point order on the row engines")
    void stringExtremes() {
        List<Aggregate> extremes = List.of(Aggregate.min(Expr.col("s"), "ms"), Aggregate.max(Expr.col("s"), "xs"));
        List<EngineKind> rows = List.of(EngineKind.ROW_BOXED, EngineKind.ROW_TUNED);
        allEngines("SELECT min(s) AS ms, max(s) AS xs FROM t", Plan.scan(table).aggregate(List.of(), extremes),
                true, rows);
        allEngines("SELECT g, min(s) AS ms, max(s) AS xs FROM t GROUP BY g",
                Plan.scan(table).aggregate(List.of("g"), extremes), false, rows);
        assertEquals("😀", new Engine().execute(Plan.scan(table).aggregate(List.of(), extremes),
                ExecConfig.rowTuned()).value(0, 1), "the emoji outranks U+FF5E");
        assertThrows(UnsupportedOperationException.class, () -> new Engine().execute(
                Plan.scan(table).aggregate(List.of(), extremes), ExecConfig.vector()));
    }

    @Test
    @DisplayName("a 64-bit SUM past the range fails on every engine instead of wrapping")
    void sumOverflowFails() {
        Schema one = Schema.of(Field.of("v", DataType.INT64));
        VectorBatch batch = VectorBatch.allocate(one, 2);
        ((LongVector) batch.column(0)).set(0, Long.MAX_VALUE - 5);
        ((LongVector) batch.column(0)).set(1, 10);
        batch.setRowCount(2);
        Plan plan = Plan.scan(InMemoryTable.of(one, List.of(batch)))
                .aggregate(List.of(), List.of(Aggregate.sum(Expr.col("v"), "s")));
        for (EngineKind kind : EngineKind.values()) {
            assertThrows(ArithmeticException.class, () -> new Engine().execute(plan, ExecConfig.of(kind)), kind.name());
        }
    }
}
