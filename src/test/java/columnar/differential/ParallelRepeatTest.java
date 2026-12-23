package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.parquet.ParquetReader;
import columnar.tpch.TpchData;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Every thread count, 100 runs each, all alike. */
@Timeout(300)
class ParallelRepeatTest {

    private static final int REPEATS = 100;

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static final Catalog memory = new Catalog();
    private static final Catalog files = new Catalog();

    @BeforeAll
    static void load() throws IOException {
        TpchData.generate(0.01, dir);
        oracle = DuckDbOracle.inMemory();
        TpchLoader.load(dir, memory, 1024);
        for (String table : List.of("customer", "orders", "lineitem", "part")) {
            Path small = dir.resolve(table + "-small.parquet");
            oracle.registerParquet(table, dir.resolve(table + ".parquet"));
            oracle.execute("COPY " + table + " TO '" + DuckDbOracle.quote(small)
                    + "' (FORMAT PARQUET, ROW_GROUP_SIZE 4096)");
            files.register(table, ParquetReader.open(small));
        }
    }

    @AfterAll
    static void close() throws IOException {
        oracle.close();
        for (String table : files.names()) {
            files.file(table).close();
        }
    }

    static Stream<String> queries() {
        return Stream.of(TpchPlans.Q1_SQL, TpchPlans.Q3_SQL, TpchPlans.Q3_GROUPED_SQL, TpchPlans.Q6_SQL,
                TpchPlans.Q12_SQL, TpchPlans.Q13_COUNTS_SQL, TpchPlans.Q14_SQL,
                "SELECT l_orderkey, l_linenumber FROM lineitem WHERE l_discount = 0.05 AND l_quantity < 5",
                "SELECT l_shipdate, l_orderkey FROM lineitem ORDER BY l_shipdate DESC LIMIT 500");
    }

    /** DuckDB settles the values; one thread settles the order. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void everyRunAlike(String sql) {
        Engine engine = new Engine();
        for (Catalog catalog : List.of(memory, files)) {
            Plan plan = Binder.bind(sql, catalog).plan();
            ExecConfig config = ExecConfig.vector().morselRows(2048);
            ResultTable one = ResultTable.of(engine.execute(plan, config));
            if (!sql.endsWith("LIMIT 500")) {
                var oracleDiff = new ResultComparator().compare(oracle.query(sql), one, false);
                assertTrue(oracleDiff.isEmpty(), oracleDiff.orElse(""));
            }
            for (int threads : new int[] {1, 2, 3, 8, 32}) {
                for (int repeat = 0; repeat < REPEATS; repeat++) {
                    ResultTable many = ResultTable.of(engine.execute(plan, config.threads(threads)));
                    var diff = new ResultComparator().compare(one, many, true);
                    assertTrue(diff.isEmpty(), threads + " threads, run " + repeat + ": " + diff.orElse(""));
                }
            }
        }
    }
}
