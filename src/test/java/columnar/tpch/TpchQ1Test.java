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
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TpchQ1Test {

    private static final List<String> COLUMNS = List.of("l_returnflag", "l_linestatus",
            "sum_qty", "sum_base_price", "sum_disc_price", "sum_charge",
            "avg_qty", "avg_price", "avg_disc", "count_order");

    @Test
    @DisplayName("full Q1 matches DuckDB at SF0.01, in order, on every engine")
    void matchesTheOracle(@TempDir Path dir) throws IOException {
        TpchData.generate(0.01, dir);
        InMemoryTable lineitem = InMemoryTable.load(dir.resolve("lineitem.tbl"), TpchSchemas.LINEITEM,
                DelimitedOptions.tbl(), ExecConfig.DEFAULT_BATCH_SIZE);
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            oracle.registerParquet("lineitem", dir.resolve("lineitem.parquet"));
            ResultTable expected = oracle.query(TpchQueries.Q1_SQL);
            assertEquals(4, expected.rows().size(), "Q1 has four returnflag/linestatus pairs");
            Engine engine = new Engine();
            for (EngineKind kind : EngineKind.values()) {
                var actual = engine.execute(TpchQueries.q1(lineitem), ExecConfig.of(kind));
                assertEquals(COLUMNS, actual.columnNames(), kind + " column names");
                assertMatches(expected, actual, true, kind.name());
            }
        }
    }

    @Test
    @DisplayName("the filter drops rows, so grouping is not over the whole table")
    void predicateIsSelective(@TempDir Path dir) throws IOException {
        TpchData.generate(0.01, dir);
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            oracle.registerParquet("lineitem", dir.resolve("lineitem.parquet"));
            long total = oracle.count("lineitem");
            long matching = (Long) oracle.query(
                    "SELECT count(*) FROM lineitem WHERE l_shipdate <= DATE '1998-09-02'")
                    .rows().get(0).get(0);
            assertTrue(matching > 0 && matching < total,
                    "Q1 should match some rows but not all: " + matching + " of " + total);
        }
    }
}
