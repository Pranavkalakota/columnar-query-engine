package columnar.sql;

import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchData;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import columnar.types.Schema;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Every TPC-H query, run from its SQL text, matches DuckDB. */
class SqlTpchTest {

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static final Catalog catalog = new Catalog();

    @BeforeAll
    static void generate() throws IOException {
        TpchData.generate(0.01, dir);
        oracle = DuckDbOracle.inMemory();
        Map<String, Schema> schemas = Map.of("customer", TpchSchemas.CUSTOMER, "orders", TpchSchemas.ORDERS,
                "lineitem", TpchSchemas.LINEITEM, "part", TpchSchemas.PART);
        for (var entry : schemas.entrySet()) {
            oracle.registerParquet(entry.getKey(), dir.resolve(entry.getKey() + ".parquet"));
            catalog.register(entry.getKey(), InMemoryTable.load(dir.resolve(entry.getKey() + ".tbl"),
                    entry.getValue(), DelimitedOptions.tbl(), ExecConfig.DEFAULT_BATCH_SIZE));
        }
    }

    @AfterAll
    static void close() {
        if (oracle != null) {
            oracle.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Q1", "Q3", "Q3_GROUPED", "Q6", "Q12", "Q14"})
    void matchesDuckDb(String name) throws ReflectiveOperationException {
        String sql = (String) TpchPlans.class.getField(name + "_SQL").get(null);
        ResultTable expected = oracle.query(sql);
        assertTrue(!expected.rows().isEmpty(), name + " returns rows");
        boolean ordered = sql.contains("ORDER BY");
        for (EngineKind kind : EngineKind.values()) {
            var result = new Engine().execute(Binder.bind(sql, catalog).plan(), ExecConfig.of(kind));
            var diff = new ResultComparator().compare(expected, ResultTable.of(result), ordered);
            assertTrue(diff.isEmpty(), name + " on " + kind + ": " + diff.orElse(""));
        }
    }
}
