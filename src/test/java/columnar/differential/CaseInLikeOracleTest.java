package columnar.differential;

import static columnar.differential.OracleAssertions.assertMatches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** CASE, IN and LIKE pinned to DuckDB, NULLs included. */
class CaseInLikeOracleTest {

    private static final Schema SCHEMA = Schema.of(
            Field.of("r_id", DataType.INT64), Field.of("a", DataType.INT32), Field.of("b", DataType.INT32),
            Field.of("d", DataType.DATE), Field.of("e", DataType.DATE),
            Field.of("v", DataType.DOUBLE), Field.of("g", DataType.VARCHAR));

    private static DuckDbOracle oracle;
    private static InMemoryTable table;

    @BeforeAll
    static void load() {
        oracle = DuckDbOracle.inMemory();
        table = SyntheticTables.create(oracle, "r", SCHEMA, 5_000, new Random(20261210L));
    }

    @AfterAll
    static void close() {
        oracle.close();
    }

    private static Expr col(String name) {
        return Expr.col(name);
    }

    private static void check(String sql, Plan plan, EngineKind... kinds) {
        ResultTable expected = oracle.query(sql);
        for (EngineKind kind : kinds.length == 0 ? EngineKind.values() : kinds) {
            for (int size : new int[] {7, 1024}) {
                assertMatches(expected, new Engine().execute(plan, ExecConfig.of(kind).batchSize(size)), false,
                        kind + " " + size + ": " + sql);
            }
        }
    }

    @Test
    @DisplayName("LIKE and NOT LIKE filters skip NULLs on every engine")
    void likeFilters() {
        for (String pattern : List.of("a%", "%b", "_", "__", "%😀%", "", "%", "B%G", "%_%", "x_y")) {
            String quoted = "'" + pattern + "'";
            check("SELECT r_id FROM r WHERE g LIKE " + quoted, Plan.scan(table, "r_id", "g")
                    .filter(col("g").like(pattern)).select("r_id"));
            check("SELECT r_id FROM r WHERE g NOT LIKE " + quoted, Plan.scan(table, "r_id", "g")
                    .filter(Expr.not(col("g").like(pattern))).select("r_id"));
        }
    }

    @Test
    @DisplayName("IN, NOT IN and <> filters match DuckDB")
    void membershipFilters() {
        Expr ints = col("a").in(Expr.lit(1L), Expr.lit(7L), Expr.lit(49L));
        Expr dates = col("d").in(Expr.date("1994-08-24"), Expr.date("1995-01-01"));
        Expr strings = col("g").in(Expr.lit("😀"), Expr.lit(""), Expr.lit("ab"));
        check("SELECT r_id FROM r WHERE a IN (1, 7, 49)", Plan.scan(table).filter(ints).select("r_id"));
        check("SELECT r_id FROM r WHERE a NOT IN (1, 7, 49)", Plan.scan(table).filter(Expr.not(ints)).select("r_id"));
        check("SELECT r_id FROM r WHERE d IN (DATE '1994-08-24', DATE '1995-01-01')",
                Plan.scan(table).filter(dates).select("r_id"));
        check("SELECT r_id FROM r WHERE g IN ('😀', '', 'ab')", Plan.scan(table).filter(strings).select("r_id"));
        check("SELECT r_id FROM r WHERE g NOT IN ('😀', '', 'ab')",
                Plan.scan(table).filter(Expr.not(strings)).select("r_id"));
        check("SELECT r_id FROM r WHERE g <> 'a'",
                Plan.scan(table).filter(col("g").binary(BinaryOp.NOT_EQUAL, Expr.lit("a"))).select("r_id"));
        check("SELECT r_id FROM r WHERE NOT (g = 'a')",
                Plan.scan(table).filter(Expr.not(col("g").binary(BinaryOp.EQUAL, Expr.lit("a")))).select("r_id"));
    }

    @Test
    @DisplayName("a NULL in the list makes a miss NULL; vectors refuse it")
    void nullInTheList() {
        Expr in = col("a").in(Expr.lit(1L), Expr.nul(DataType.INT32));
        check("SELECT r_id FROM r WHERE a IN (1, NULL)", Plan.scan(table).filter(in).select("r_id"),
                EngineKind.ROW_BOXED, EngineKind.ROW_TUNED);
        check("SELECT r_id FROM r WHERE a NOT IN (1, NULL)", Plan.scan(table).filter(Expr.not(in)).select("r_id"),
                EngineKind.ROW_BOXED, EngineKind.ROW_TUNED);
        assertThrows(UnsupportedOperationException.class,
                () -> new Engine().execute(Plan.scan(table).filter(in), ExecConfig.vector()));
    }

    @Test
    @DisplayName("every comparison of two int or date columns matches")
    void columnComparisons() {
        String[] symbols = {"=", "<>", "<", "<=", ">", ">="};
        BinaryOp[] ops = {BinaryOp.EQUAL, BinaryOp.NOT_EQUAL, BinaryOp.LESS, BinaryOp.LESS_OR_EQUAL,
            BinaryOp.GREATER, BinaryOp.GREATER_OR_EQUAL};
        for (int i = 0; i < ops.length; i++) {
            check("SELECT r_id FROM r WHERE a " + symbols[i] + " b",
                    Plan.scan(table).filter(col("a").binary(ops[i], col("b"))).select("r_id"));
            check("SELECT r_id FROM r WHERE d " + symbols[i] + " e",
                    Plan.scan(table).filter(col("d").binary(ops[i], col("e"))).select("r_id"));
        }
    }

    @Test
    @DisplayName("CASE: NULL conditions fall through, no ELSE gives NULL")
    void caseSemantics() {
        Expr nested = Expr.cases(List.of(
                Expr.when(col("a").binary(BinaryOp.LESS, Expr.lit(20L)), Expr.cases(List.of(
                        Expr.when(col("g").like("%a%"), col("v"))), Expr.lit(-1L))),
                Expr.when(col("d").binary(BinaryOp.GREATER, col("e")), Expr.lit(5L)),
                Expr.when(col("v").isNull(), Expr.lit(2.5))), null);
        check("SELECT r_id, CASE WHEN a < 20 THEN CASE WHEN g LIKE '%a%' THEN v ELSE -1 END"
                        + " WHEN d > e THEN 5 WHEN v IS NULL THEN 2.5 END AS x FROM r",
                Plan.scan(table).project(List.of("r_id", "x"), List.of(col("r_id"), nested)));
        Expr flags = Expr.cases(List.of(Expr.when(col("a").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(25L)),
                col("b"))), Expr.lit(100L));
        check("SELECT g, sum(CASE WHEN a >= 25 THEN b ELSE 100 END) AS s,"
                        + " avg(CASE WHEN a >= 25 THEN b ELSE 100 END) AS m, sum(" + "CASE WHEN g = 'a' THEN 1 END) AS c"
                        + " FROM r GROUP BY g",
                Plan.scan(table).aggregate(List.of("g"), List.of(Aggregate.sum(flags, "s"), Aggregate.avg(flags, "m"),
                        Aggregate.sum(Expr.cases(List.of(Expr.when(col("g").binary(BinaryOp.EQUAL, Expr.lit("a")),
                                Expr.lit(1L))), null), "c"))));
        check("SELECT sum(CASE WHEN a >= 25 THEN b ELSE 100 END) AS s FROM r",
                Plan.scan(table).aggregate(List.of(), List.of(Aggregate.sum(flags, "s"))));
        Expr ids = Expr.cases(List.of(Expr.when(col("g").like("a%"), col("r_id"))), Expr.lit(-3L));
        check("SELECT sum(CASE WHEN g LIKE 'a%' THEN r_id ELSE -3 END) AS s FROM r",
                Plan.scan(table).aggregate(List.of(), List.of(Aggregate.sum(ids, "s"))));
    }

    @Test
    @DisplayName("every CASE branch comes back as the CASE's type")
    void caseWidensBranches() {
        Expr wide = Expr.cases(List.of(Expr.when(col("a").isNotNull(), col("a"))), Expr.lit(0L));
        Expr real = Expr.cases(List.of(Expr.when(col("a").isNotNull(), col("r_id"))), Expr.lit(0.5));
        Plan plan = Plan.scan(table).project(List.of("w", "x"), List.of(wide, real));
        for (EngineKind kind : List.of(EngineKind.ROW_BOXED, EngineKind.ROW_TUNED)) {
            for (List<Object> row : new Engine().execute(plan, ExecConfig.of(kind)).rows()) {
                assertTrue(row.get(0) instanceof Long && row.get(1) instanceof Double, kind + " " + row);
            }
        }
    }

    @Test
    @DisplayName("malformed CASE, IN and LIKE are refused when built")
    void refusals() {
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(table).filter(col("a").like("x")));
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(table).filter(col("g").in(Expr.lit(1L))));
        assertThrows(IllegalArgumentException.class, () -> Expr.cases(List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(table).project(List.of("x"), List.of(
                Expr.cases(List.of(Expr.when(col("a").isNull(), Expr.lit("s"))), Expr.lit(1L)))));
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(table).project(List.of("x"), List.of(
                Expr.cases(List.of(Expr.when(col("a"), Expr.lit(1L))), null))));
    }
}
