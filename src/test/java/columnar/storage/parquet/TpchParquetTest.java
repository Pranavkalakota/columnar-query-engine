package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.plan.Plan;
import columnar.tpch.TpchData;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The phase gate: SF0.1 TPC-H Parquet, every value, against DuckDB. */
class TpchParquetTest {

    @TempDir
    static Path dir;

    @BeforeAll
    static void generate() {
        TpchData.generate(0.1, dir);
    }

    @Test
    @DisplayName("every column and row of every SF0.1 table matches DuckDB reading the same file")
    void everyValueMatches() throws IOException {
        try (DuckDbOracle duck = DuckDbOracle.inMemory()) {
            for (String table : TpchData.TABLES) {
                Path file = dir.resolve(table + ".parquet");
                ResultTable expected = duck.query("SELECT * FROM read_parquet('" + DuckDbOracle.quote(file) + "')");
                try (ParquetReader reader = ParquetReader.open(file)) {
                    var result = new columnar.Engine().execute(Plan.scan(reader), columnar.ExecConfig.vector());
                    var diff = new ResultComparator().compare(expected, ResultTable.of(result), true);
                    assertTrue(diff.isEmpty(), table + ": " + diff.orElse(""));
                }
            }
        }
    }
}
