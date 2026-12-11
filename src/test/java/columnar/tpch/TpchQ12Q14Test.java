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

class TpchQ12Q14Test {

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static InMemoryTable orders;
    private static InMemoryTable lineitem;
    private static InMemoryTable part;

    @BeforeAll
    static void generate() throws IOException {
        TpchData.generate(0.01, dir);
        oracle = DuckDbOracle.inMemory();
        for (String table : List.of("orders", "lineitem", "part")) {
            oracle.registerParquet(table, dir.resolve(table + ".parquet"));
        }
        orders = load("orders", TpchSchemas.ORDERS);
        lineitem = load("lineitem", TpchSchemas.LINEITEM);
        part = load("part", TpchSchemas.PART);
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
    @DisplayName("TPC-H Q12 matches DuckDB on every engine")
    void q12() {
        ResultTable expected = oracle.query(TpchPlans.Q12_SQL);
        assertEquals(2, expected.rows().size(), "one row per ship mode");
        for (List<Object> row : expected.rows()) {
            assertTrue(((Number) row.get(1)).longValue() > 0 && ((Number) row.get(2)).longValue() > 0, row.toString());
        }
        for (EngineKind kind : EngineKind.values()) {
            assertMatches(expected, new Engine().execute(TpchPlans.q12(orders, lineitem), ExecConfig.of(kind)),
                    true, kind.name());
        }
    }

    @Test
    @DisplayName("TPC-H Q14 matches DuckDB on every engine")
    void q14() {
        ResultTable expected = oracle.query(TpchPlans.Q14_SQL);
        double share = ((Number) expected.rows().get(0).get(0)).doubleValue();
        assertTrue(share > 5 && share < 30, "a plausible promo share: " + share);
        for (EngineKind kind : EngineKind.values()) {
            assertMatches(expected, new Engine().execute(TpchPlans.q14(lineitem, part), ExecConfig.of(kind)),
                    true, kind.name());
        }
    }
}
