package columnar.tpch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.QueryResult;
import columnar.catalog.Catalog;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.sql.Binder;
import columnar.storage.parquet.ParquetReader;
import columnar.types.DataType;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** TPC-H over DuckDB's own DECIMAL(15,2) columns, compared exactly. */
class TpchDecimalTest {

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static final Catalog catalog = new Catalog();
    private static final List<ParquetReader> files = new ArrayList<>();

    @BeforeAll
    static void load() throws IOException {
        oracle = DuckDbOracle.inMemory();
        oracle.loadExtension("tpch");
        oracle.execute("CALL dbgen(sf=0.01)");
        for (String table : List.of("customer", "orders", "lineitem", "part")) {
            Path file = dir.resolve(table + ".parquet");
            oracle.execute("COPY " + table + " TO '" + DuckDbOracle.quote(file) + "' (FORMAT PARQUET, ROW_GROUP_SIZE 8192)");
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

    @Test
    @DisplayName("the money columns arrive as DECIMAL with scale 2")
    void columnsAreDecimal() {
        var schema = files.get(2).schema();
        for (String name : List.of("l_quantity", "l_extendedprice", "l_discount", "l_tax")) {
            var field = schema.field(schema.requireIndexOf(name));
            assertEquals(DataType.DECIMAL, field.type(), name);
            assertEquals(2, field.scale(), name);
        }
    }

    @Test
    @DisplayName("Q1's sums come back as exact BigDecimals at DuckDB's scales")
    void sumsAreExact() {
        QueryResult result = new Engine().execute(TpchPlans.Q1_SQL, catalog, ExecConfig.vector());
        List<Object> first = result.rows().get(0);
        assertEquals(new BigDecimal("0.01"), ((BigDecimal) first.get(2)).ulp(), "sum_qty scale");
        assertEquals(new BigDecimal("0.000001"), ((BigDecimal) first.get(5)).ulp(), "sum_charge scale");
        assertInstanceOf(Double.class, first.get(6), "avg_qty is a DOUBLE");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Q1", "Q3", "Q6", "Q12", "Q14", "Q13 counts"})
    void matchesDuckDbExactly(String name) {
        String sql = switch (name) {
            case "Q1" -> TpchPlans.Q1_SQL;
            case "Q3" -> TpchPlans.Q3_SQL;
            case "Q6" -> TpchPlans.Q6_SQL;
            case "Q12" -> TpchPlans.Q12_SQL;
            case "Q14" -> TpchPlans.Q14_SQL;
            default -> TpchPlans.Q13_COUNTS_SQL;
        };
        ResultTable expected = oracle.query(sql);
        assertTrue(expected.rowCount() > 0, name);
        boolean ordered = sql.contains("ORDER BY");
        for (EngineKind kind : EngineKind.values()) {
            for (int threads : kind == EngineKind.VECTOR ? new int[] {1, 4} : new int[] {1}) {
                ExecConfig config = ExecConfig.of(kind).threads(threads);
                QueryResult result = new Engine().execute(Binder.bind(sql, catalog).plan(), config);
                var diff = new ResultComparator().compare(expected, ResultTable.of(result), ordered);
                assertTrue(diff.isEmpty(), config + ": " + diff.orElse(""));
            }
        }
    }
}
