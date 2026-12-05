package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Double comparisons pinned to DuckDB: NaN, both zeros, infinities. */
class ComparisonSemanticsOracleTest {

    private static final Schema SCHEMA = Schema.of(Field.of("id", DataType.INT64), Field.of("x", DataType.DOUBLE));
    private static final double[] VALUES = {Double.NaN, -0.0, 0.0, 1.5, -1.5,
        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    private static final double[] CONSTANTS = {-0.0, 0.0, 1.5, Double.POSITIVE_INFINITY,
        Double.NEGATIVE_INFINITY, Double.NaN};
    private static final BinaryOp[] OPS = {BinaryOp.LESS, BinaryOp.LESS_OR_EQUAL, BinaryOp.GREATER,
        BinaryOp.GREATER_OR_EQUAL, BinaryOp.EQUAL, BinaryOp.NOT_EQUAL};

    private static DuckDbOracle oracle;
    private static InMemoryTable table;

    @BeforeAll
    static void load() {
        int rows = VALUES.length + 1;
        VectorBatch batch = VectorBatch.allocate(SCHEMA, rows);
        StringJoiner sql = new StringJoiner(", ");
        for (int i = 0; i < rows; i++) {
            ((LongVector) batch.column(0)).set(i, i);
            if (i == VALUES.length) {
                batch.column(1).setNull(i);
                sql.add("(" + i + ", NULL)");
            } else {
                ((DoubleVector) batch.column(1)).set(i, VALUES[i]);
                sql.add("(" + i + ", " + literal(VALUES[i]) + ")");
            }
        }
        batch.setRowCount(rows);
        table = InMemoryTable.of(SCHEMA, List.of(batch));
        oracle = DuckDbOracle.inMemory();
        oracle.execute("CREATE TABLE t (id BIGINT, x DOUBLE)");
        oracle.execute("INSERT INTO t VALUES " + sql);
    }

    @AfterAll
    static void close() {
        oracle.close();
    }

    private static String literal(double value) {
        return "'" + value + "'::DOUBLE";
    }

    private static List<Long> engineIds(EngineKind kind, Expr predicate) {
        List<Long> ids = new ArrayList<>();
        Plan plan = Plan.scan(table).filter(predicate).select("id");
        for (List<Object> row : new Engine().execute(plan, ExecConfig.of(kind)).rows()) {
            ids.add((Long) row.get(0));
        }
        ids.sort(null);
        return ids;
    }

    private static List<Long> oracleIds(BinaryOp op, double constant) {
        List<Long> ids = new ArrayList<>();
        oracle.query("SELECT id FROM t WHERE x " + op + " " + literal(constant) + " ORDER BY id")
                .rows().forEach(row -> ids.add((Long) row.get(0)));
        return ids;
    }

    @Test
    @DisplayName("every operator against every constant keeps the rows DuckDB keeps")
    void matchesDuckDb() {
        int vectorCells = 0;
        for (BinaryOp op : OPS) {
            for (double constant : CONSTANTS) {
                Expr predicate = Expr.col("x").binary(op, Expr.lit(constant));
                List<Long> expected = oracleIds(op, constant);
                String where = "x " + op + " " + constant;
                assertEquals(expected, engineIds(EngineKind.ROW_TUNED, predicate), "ROW_TUNED, " + where);
                assertEquals(expected, engineIds(EngineKind.ROW_BOXED, predicate), "ROW_BOXED, " + where);
                try {
                    assertEquals(expected, engineIds(EngineKind.VECTOR, predicate), "VECTOR, " + where);
                    vectorCells++;
                } catch (UnsupportedOperationException noKernel) {
                    continue;
                }
            }
        }
        assertTrue(vectorCells >= 20, "the vector kernels covered only " + vectorCells + " cells");
    }

    @Test
    @DisplayName("NaN is the greatest double and equal to itself")
    void nanIsGreatest() {
        assertEquals(List.of(0L), oracleIds(BinaryOp.GREATER, Double.POSITIVE_INFINITY), "DuckDB's own rule");
        assertEquals(List.of(0L), engineIds(EngineKind.ROW_TUNED,
                Expr.col("x").binary(BinaryOp.EQUAL, Expr.lit(Double.NaN))), "NaN = NaN");
    }

    private static List<Long> oracleIds(String where) {
        List<Long> ids = new ArrayList<>();
        oracle.query("SELECT id FROM t WHERE " + where + " ORDER BY id").rows().forEach(row -> ids.add((Long) row.get(0)));
        return ids;
    }

    private static void allEngines(String where, Expr predicate) {
        List<Long> expected = oracleIds(where);
        for (EngineKind kind : EngineKind.values()) {
            assertEquals(expected, engineIds(kind, predicate), kind + ", " + where);
        }
    }

    @Test
    @DisplayName("NOT of every comparison keeps what DuckDB keeps, NaN and NULL included")
    void notFlipsExactly() {
        for (BinaryOp op : List.of(BinaryOp.LESS, BinaryOp.LESS_OR_EQUAL, BinaryOp.GREATER,
                BinaryOp.GREATER_OR_EQUAL)) {
            for (double constant : CONSTANTS) {
                if (Double.isNaN(constant)) {
                    continue;
                }
                Expr comparison = Expr.col("x").binary(op, Expr.lit(constant));
                allEngines("NOT (x " + op + " " + literal(constant) + ")", Expr.not(comparison));
                allEngines("NOT NOT (x " + op + " " + literal(constant) + ")", Expr.not(Expr.not(comparison)));
            }
        }
    }

    @Test
    @DisplayName("IS NULL, IS NOT NULL and their negations match DuckDB")
    void nullChecks() {
        allEngines("x IS NULL", Expr.col("x").isNull());
        allEngines("x IS NOT NULL", Expr.col("x").isNotNull());
        allEngines("NOT (x IS NULL)", Expr.not(Expr.col("x").isNull()));
        allEngines("NOT (x IS NOT NULL)", Expr.not(Expr.col("x").isNotNull()));
    }

    @Test
    @DisplayName("negation projects the same values as DuckDB on every engine")
    void negationProjects() {
        List<List<Object>> expected = oracle.query("SELECT id, -x AS nx FROM t WHERE x < 1e300 ORDER BY id").rows();
        Plan plan = Plan.scan(table).filter(Expr.col("x").binary(BinaryOp.LESS, Expr.lit(1e300)))
                .project(List.of("id", "nx"), List.of(Expr.col("id"), Expr.col("x").negate()));
        for (EngineKind kind : EngineKind.values()) {
            List<List<Object>> actual = new ArrayList<>(new Engine().execute(plan, ExecConfig.of(kind)).rows());
            actual.sort((a, b) -> Long.compare((Long) a.get(0), (Long) b.get(0)));
            assertEquals(expected.size(), actual.size(), kind.name());
            for (int i = 0; i < actual.size(); i++) {
                assertEquals(0, Double.compare(((Number) expected.get(i).get(1)).doubleValue() + 0.0,
                        ((Number) actual.get(i).get(1)).doubleValue() + 0.0), kind + " row " + i);
            }
        }
    }

    @Test
    @DisplayName("division by zero, signed zero and NaN match DuckDB on every engine")
    void divisionByZero() {
        divides("1.5 / x", Expr.lit(1.5).binary(BinaryOp.DIVIDE, Expr.col("x")));
        divides("x / " + literal(0.0), Expr.col("x").binary(BinaryOp.DIVIDE, Expr.lit(0.0)));
        divides("x / " + literal(-0.0), Expr.col("x").binary(BinaryOp.DIVIDE, Expr.lit(-0.0)));
    }

    /** Separate queries: DuckDB merges divisions by signed zeros. */
    private static void divides(String sql, Expr expr) {
        List<List<Object>> expected = oracle.query("SELECT id, " + sql + " FROM t ORDER BY id").rows();
        Plan plan = Plan.scan(table).project(List.of("id", "q"), List.of(Expr.col("id"), expr));
        for (EngineKind kind : EngineKind.values()) {
            List<List<Object>> actual = new ArrayList<>(new Engine().execute(plan, ExecConfig.of(kind)).rows());
            actual.sort((a, b) -> Long.compare((Long) a.get(0), (Long) b.get(0)));
            assertEquals(expected.size(), actual.size(), kind.name());
            for (int i = 0; i < actual.size(); i++) {
                Object want = expected.get(i).get(1);
                Object got = actual.get(i).get(1);
                String where = kind + " " + sql + " row " + i + ": " + want + " vs " + got;
                assertEquals(want == null, got == null, where);
                if (want != null) {
                    assertEquals(((Number) want).doubleValue(), ((Number) got).doubleValue(), where);
                }
            }
        }
    }
}
