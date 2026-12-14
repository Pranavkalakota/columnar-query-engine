package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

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
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Generated SQL on every engine against DuckDB; -Dsql.fuzz=N runs more. */
class RandomSqlTest {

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
        Random random = new Random(20261214L);
        oracle = DuckDbOracle.inMemory();
        catalog.register("t", SyntheticTables.create(oracle, "t", T, 3_000, random));
        catalog.register("u", SyntheticTables.create(oracle, "u", U, 800, random));
    }

    @AfterAll
    static void close() {
        oracle.close();
    }

    static LongStream seeds() {
        return LongStream.range(0, Long.getLong("sql.fuzz", 1000));
    }

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void matchesDuckDb(long seed) {
        SqlGenerator generator = new SqlGenerator(seed);
        String sql = generator.query();
        ResultTable expected;
        try {
            expected = oracle.query(sql);
        } catch (RuntimeException e) {
            fail("DuckDB rejected seed " + seed + ": " + sql, e);
            return;
        }
        for (EngineKind kind : EngineKind.values()) {
            for (int batch : new int[] {7, 1024}) {
                QueryResult result;
                try {
                    result = new Engine().execute(Binder.bind(sql, catalog).plan(),
                            ExecConfig.of(kind).batchSize(batch));
                } catch (RuntimeException e) {
                    fail(kind + " failed on: " + sql, e);
                    return;
                }
                var diff = new ResultComparator().compare(expected, ResultTable.of(result), generator.ordered());
                assertTrue(diff.isEmpty(), kind + " batch " + batch + " on " + sql + ": " + diff.orElse(""));
            }
        }
    }
}
