package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.sql.Binder;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Files from a second writer: v2 pages, dictionary fallback, NaN statistics. */
class PyarrowFixtureTest {

    private static final String[] QUERIES = {
        "SELECT * FROM f",
        "SELECT count(*) AS c, count(none) AS n, sum(i8) AS a, sum(u16) AS b, max(many) AS m FROM f",
        "SELECT f64 FROM f WHERE f64 > 1400",
        "SELECT i64, dt FROM f WHERE i64 = 0 OR dt < DATE '1946-01-01'",
        "SELECT few, count(*) AS c FROM f WHERE b GROUP BY few",
        "SELECT many FROM f WHERE many >= 'row-99' AND f32 < 0",
        "SELECT i32 FROM f WHERE i32 IS NULL OR i16 BETWEEN -100 AND 100",
    };

    static Path fixture(String name) {
        return Path.of("src/test/resources/parquet", name + ".parquet");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"v1-snappy-small-pages", "v2-snappy-fallback", "v2-gzip-plain", "v1-uncompressed-stats"})
    @DisplayName("every fixture answers like DuckDB reading the same file, on every engine")
    void matchesDuckDb(String name) throws IOException {
        try (DuckDbOracle duck = DuckDbOracle.inMemory(); ParquetReader reader = ParquetReader.open(fixture(name))) {
            duck.execute("CREATE TABLE f AS SELECT * FROM read_parquet('" + DuckDbOracle.quote(fixture(name)) + "')");
            Catalog catalog = new Catalog().register("f", reader);
            assertEquals("(i8 INT32, i16 INT32, i32 INT32, u16 INT32, i64 INT64, f32 DOUBLE, f64 DOUBLE, b BOOLEAN,"
                    + " dt DATE, few VARCHAR, many VARCHAR, none VARCHAR)", reader.schema().toString());
            for (String sql : QUERIES) {
                ResultTable expected = duck.query(sql.replace("f32 < 0", "f32::DOUBLE < 0"));
                for (EngineKind kind : EngineKind.values()) {
                    for (boolean zoneMaps : new boolean[] {true, false}) {
                        ExecConfig config = ExecConfig.of(kind).batchSize(64).zoneMaps(zoneMaps);
                        var result = new Engine().execute(Binder.bind(sql, catalog).plan(), config);
                        var diff = new ResultComparator().compare(expected, ResultTable.of(result), false);
                        assertTrue(diff.isEmpty(), name + " " + config + " " + sql + ": " + diff.orElse(""));
                    }
                }
            }
        }
    }
}
