package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.parquet.ParquetReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Any thread count gives one thread's rows, in one thread's order. */
class ParallelSqlTest {

    static final int[] THREADS = {2, 3, 8, 32};

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static final Catalog memory = new Catalog();
    private static final Catalog files = new Catalog();

    @BeforeAll
    static void load() throws IOException {
        Random random = new Random(20261218L);
        oracle = DuckDbOracle.inMemory();
        memory.register("t", SyntheticTables.create(oracle, "t", SqlOracleTest.T, 3_000, random));
        memory.register("u", SyntheticTables.create(oracle, "u", SqlOracleTest.U, 800, random));
        for (String table : new String[] {"t", "u"}) {
            Path file = dir.resolve(table + ".parquet");
            oracle.execute("COPY " + table + " TO '" + DuckDbOracle.quote(file)
                    + "' (FORMAT PARQUET, ROW_GROUP_SIZE 100)");
            files.register(table, ParquetReader.open(file));
        }
    }

    @AfterAll
    static void close() throws IOException {
        oracle.close();
        files.file("t").close();
        files.file("u").close();
    }

    static Stream<String> queries() {
        return SqlOracleTest.queries();
    }

    /** Ordered comparison, though most queries leave the order open. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void sameRowsInTheSameOrder(String sql) {
        Engine engine = new Engine();
        for (Catalog catalog : List.of(memory, files)) {
            Plan plan = Binder.bind(sql, catalog).plan();
            for (boolean optimized : new boolean[] {true, false}) {
                ExecConfig config = ExecConfig.vector().batchSize(16).morselRows(64).optimizer(optimized);
                ResultTable one = ResultTable.of(engine.execute(plan, config));
                for (int threads : THREADS) {
                    ResultTable many = ResultTable.of(engine.execute(plan, config.threads(threads)));
                    var diff = new ResultComparator().compare(one, many, true);
                    assertTrue(diff.isEmpty(), threads + " threads: " + diff.orElse(""));
                }
            }
        }
    }
}
