package columnar.tpch;

import static columnar.differential.OracleAssertions.assertMatches;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TpchQ6Test {

    @Test
    @DisplayName("TPC-H Q6 matches DuckDB at SF0.01 on every engine, and the engines agree exactly")
    void q6MatchesTheOracle(@TempDir Path dir) throws IOException {
        TpchData.generate(0.01, dir);
        InMemoryTable lineitem = InMemoryTable.load(dir.resolve("lineitem.tbl"), TpchSchemas.LINEITEM,
                DelimitedOptions.tbl(), ExecConfig.DEFAULT_BATCH_SIZE);
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            oracle.registerParquet("lineitem", dir.resolve("lineitem.parquet"));
            ResultTable expected = oracle.query(TpchQueries.Q6_SQL);
            assertNotNull(expected.rows().get(0).get(0), "the oracle should find matching rows");
            Engine engine = new Engine();
            Object reference = null;
            for (EngineKind kind : EngineKind.values()) {
                var actual = engine.execute(TpchQueries.q6(lineitem), ExecConfig.of(kind));
                assertMatches(expected, actual, true, kind.name());
                if (reference == null) {
                    reference = actual.value(0, 0);
                }
                assertEquals(reference, actual.value(0, 0), "engines must agree exactly: " + kind);
            }
        }
    }

    @Test
    @DisplayName("the filter actually selects a subset, so the query is not trivially right")
    void predicateIsSelective(@TempDir Path dir) throws IOException {
        TpchData.generate(0.01, dir);
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            oracle.registerParquet("lineitem", dir.resolve("lineitem.parquet"));
            long total = oracle.count("lineitem");
            long matching = (Long) oracle.query(
                    "SELECT count(*) FROM lineitem WHERE " + TpchQueries.Q6_SQL.split("WHERE")[1])
                    .rows().get(0).get(0);
            assertTrue(matching > 0 && matching < total,
                    "Q6 should match some rows but not all: " + matching + " of " + total);
            assertEquals(60175L, total, "SF0.01 lineitem");
        }
    }
}
