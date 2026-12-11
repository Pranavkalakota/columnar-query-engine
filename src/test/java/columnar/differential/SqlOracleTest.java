package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.QueryResult;
import columnar.catalog.Catalog;
import columnar.sql.Binder;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Hand-written SQL, bound and run on every engine, against DuckDB. */
class SqlOracleTest {

    private static final Schema T = Schema.of(
            Field.of("t_id", DataType.INT64), Field.of("t_k", DataType.INT32),
            Field.of("t_g", DataType.VARCHAR), Field.of("t_d", DataType.DATE),
            Field.of("t_v", DataType.DOUBLE), Field.of("t_n", DataType.INT64));
    private static final Schema U = Schema.of(
            Field.of("u_id", DataType.INT64), Field.of("u_n", DataType.INT64),
            Field.of("u_s", DataType.VARCHAR), Field.of("u_w", DataType.DOUBLE));

    private static DuckDbOracle oracle;
    private static final Catalog catalog = new Catalog();

    @BeforeAll
    static void load() {
        Random random = new Random(20261211L);
        oracle = DuckDbOracle.inMemory();
        catalog.register("t", SyntheticTables.create(oracle, "t", T, 3_000, random));
        catalog.register("u", SyntheticTables.create(oracle, "u", U, 800, random));
    }

    @AfterAll
    static void close() {
        oracle.close();
    }

    static Stream<String> queries() {
        return Stream.of(SqlQueries.ALL);
    }

    /** Row engines must match; the vector engine matches or refuses. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void matchesDuckDb(String sql) {
        ResultTable expected = oracle.query(sql);
        boolean ordered = sql.contains("-- ordered");
        for (EngineKind kind : EngineKind.values()) {
            for (int batch : new int[] {7, 1024}) {
                var plan = Binder.bind(sql, catalog).plan();
                QueryResult result;
                try {
                    result = new Engine().execute(plan, ExecConfig.of(kind).batchSize(batch));
                } catch (UnsupportedOperationException refused) {
                    assertEquals(EngineKind.VECTOR, kind, "only the vector engine may refuse: " + refused);
                    continue;
                }
                var diff = new ResultComparator().compare(expected, ResultTable.of(result), ordered);
                assertTrue(diff.isEmpty(), kind + " batch " + batch + ": " + diff.orElse(""));
            }
        }
    }
}
