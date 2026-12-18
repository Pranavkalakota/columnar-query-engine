package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.QueryResult;
import columnar.catalog.Catalog;
import columnar.sql.Binder;
import columnar.storage.parquet.ParquetReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The same SQL, with both tables read from DuckDB-written Parquet. */
class ParquetSqlOracleTest {

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static final Catalog catalog = new Catalog();
    private static final List<ParquetReader> files = new ArrayList<>();

    @BeforeAll
    static void load() throws IOException {
        Random random = new Random(20261211L);
        oracle = DuckDbOracle.inMemory();
        SyntheticTables.create(oracle, "t", SqlOracleTest.T, 3_000, random);
        SyntheticTables.create(oracle, "u", SqlOracleTest.U, 800, random);
        for (String table : new String[] {"t", "u"}) {
            Path file = dir.resolve(table + ".parquet");
            oracle.execute("COPY " + table + " TO '" + DuckDbOracle.quote(file)
                    + "' (FORMAT PARQUET, ROW_GROUP_SIZE 500)");
            files.add(ParquetReader.open(file));
            catalog.register(table, files.getLast());
        }
    }

    @AfterAll
    static void close() throws IOException {
        oracle.close();
        for (ParquetReader file : files) {
            file.close();
        }
    }

    static Stream<String> queries() {
        return SqlOracleTest.queries();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void matchesDuckDb(String sql) {
        ResultTable expected = oracle.query(sql);
        boolean ordered = sql.contains("-- ordered");
        for (EngineKind kind : EngineKind.values()) {
            for (ExecConfig config : OptimizerVariants.of(kind)) {
                QueryResult result = new Engine().execute(Binder.bind(sql, catalog).plan(), config);
                var diff = new ResultComparator().compare(expected, ResultTable.of(result), ordered);
                assertTrue(diff.isEmpty(), config + ": " + diff.orElse(""));
            }
        }
    }
}
