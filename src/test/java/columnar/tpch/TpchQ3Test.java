package columnar.tpch;

import static columnar.differential.OracleAssertions.assertMatches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultTable;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.types.Schema;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TpchQ3Test {

    private static final List<String> COLUMNS = List.of("l_orderkey", "o_orderdate", "o_shippriority", "revenue");

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static InMemoryTable customer;
    private static InMemoryTable orders;
    private static InMemoryTable lineitem;

    @BeforeAll
    static void generate() throws IOException {
        TpchData.generate(0.01, dir);
        oracle = DuckDbOracle.inMemory();
        for (String table : List.of("customer", "orders", "lineitem")) {
            oracle.registerParquet(table, dir.resolve(table + ".parquet"));
        }
        customer = load("customer", TpchSchemas.CUSTOMER);
        orders = load("orders", TpchSchemas.ORDERS);
        lineitem = load("lineitem", TpchSchemas.LINEITEM);
    }

    @AfterAll
    static void close() {
        if (oracle != null) {
            oracle.close();
        }
    }

    private static InMemoryTable load(String table, Schema schema) throws IOException {
        return InMemoryTable.load(dir.resolve(table + ".tbl"), schema, DelimitedOptions.tbl(),
                ExecConfig.DEFAULT_BATCH_SIZE);
    }

    @Test
    @DisplayName("TPC-H Q3 matches DuckDB in order, on every engine")
    void topTenMatches() {
        ResultTable expected = oracle.query(TpchQueries.Q3_SQL);
        assertEquals(10, expected.rows().size(), "Q3 returns its top ten");
        Engine engine = new Engine();
        for (EngineKind kind : EngineKind.values()) {
            var actual = engine.execute(TpchQueries.q3(customer, orders, lineitem), ExecConfig.of(kind));
            assertEquals(COLUMNS, actual.columnNames(), kind + " column names");
            assertMatches(expected, actual, true, kind.name());
        }
    }

    @Test
    @DisplayName("every group matches, not only the ten that survive the limit")
    void everyGroupMatches() {
        ResultTable expected = oracle.query(TpchQueries.Q3_GROUPED_SQL);
        assertTrue(expected.rows().size() > 10, "enough groups that the limit hides some");
        Engine engine = new Engine();
        for (EngineKind kind : EngineKind.values()) {
            assertMatches(expected, engine.execute(TpchQueries.q3Grouped(customer, orders, lineitem),
                    ExecConfig.of(kind)), false, kind.name());
        }
    }
}
