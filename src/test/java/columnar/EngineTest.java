package columnar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchData;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import columnar.types.Schema;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EngineTest {

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static InMemoryTable customer;
    private static InMemoryTable orders;
    private static InMemoryTable lineitem;

    @BeforeAll
    static void load() throws IOException {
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
        oracle.close();
    }

    private static InMemoryTable load(String table, Schema schema) throws IOException {
        return InMemoryTable.load(dir.resolve(table + ".tbl"), schema, DelimitedOptions.tbl(), 1024);
    }

    /** One plan, every engine, three batch sizes, all against DuckDB. */
    private static void check(String name, Plan plan, String sql) {
        ResultTable expected = oracle.query(sql);
        Engine engine = new Engine();
        for (EngineKind kind : EngineKind.values()) {
            for (int size : new int[] {1, 7, 1025}) {
                ExecConfig config = ExecConfig.of(kind).batchSize(size);
                QueryResult result = engine.execute(plan, config);
                ResultTable actual = ResultTable.of(result.columnNames(), result.rows());
                var diff = new ResultComparator().compare(expected, actual, true);
                assertTrue(diff.isEmpty(), name + " on " + config + ": " + diff.orElse(""));
            }
        }
    }

    @Test
    @DisplayName("Q6 from one plan matches DuckDB on every engine")
    void q6() {
        check("Q6", TpchPlans.q6(lineitem), TpchPlans.Q6_SQL);
    }

    @Test
    @DisplayName("Q1 from one plan matches DuckDB on every engine, in order")
    void q1() {
        check("Q1", TpchPlans.q1(lineitem), TpchPlans.Q1_SQL);
    }

    @Test
    @DisplayName("Q3 from one plan matches DuckDB on every engine, in order")
    void q3() {
        check("Q3", TpchPlans.q3(customer, orders, lineitem), TpchPlans.Q3_SQL);
    }

    @Test
    @DisplayName("a scan with named columns returns only those")
    void scanProjects() {
        Plan plan = Plan.scan(lineitem, "l_orderkey", "l_tax").limit(3);
        for (EngineKind kind : EngineKind.values()) {
            QueryResult result = new Engine().execute(plan, ExecConfig.of(kind));
            assertEquals(List.of("l_orderkey", "l_tax"), result.columnNames());
            assertEquals(3, result.rowCount());
        }
    }

    @Test
    @DisplayName("bad configs fail before anything runs")
    void refusesBadConfigs() {
        Plan plan = TpchPlans.q6(lineitem);
        Engine engine = new Engine();
        assertThrows(UnsupportedOperationException.class, () -> engine.execute(plan, ExecConfig.vector().threads(4)));
        assertThrows(IllegalArgumentException.class, () -> engine.vectorPlan(plan, ExecConfig.rowTuned()));
        assertThrows(IllegalArgumentException.class, () -> engine.rowPlan(plan, ExecConfig.vector()));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().batchSize(0));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().threads(0));
    }
}
