package columnar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.exec.agg.Aggregate;
import columnar.exec.row.BoxedRowScan;
import columnar.exec.row.RowProject;
import columnar.exec.row.RowScan;
import columnar.exec.row.RowSelect;
import columnar.exec.vec.VectorAggregate;
import columnar.exec.vec.VectorGroupedAggregate;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchData;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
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

    private static final Schema SMALL = Schema.of(Field.of("id", DataType.INT64),
            Field.of("s", DataType.VARCHAR), Field.of("v", DataType.DOUBLE));

    /** Rows of id, one of two strings, and a double. */
    private static InMemoryTable small(int rows) {
        VectorBatch batch = VectorBatch.allocate(SMALL, Math.max(1, rows));
        for (int r = 0; r < rows; r++) {
            ((LongVector) batch.column(0)).set(r, r);
            ((StringVector) batch.column(1)).append(r % 2 == 0 ? "even" : "odd");
            ((DoubleVector) batch.column(2)).set(r, r * 1.5);
        }
        batch.setRowCount(rows);
        return InMemoryTable.of(SMALL, List.of(batch));
    }

    @Test
    @DisplayName("the row engines differ only in their scan, and a column pick does not box")
    void rowOperators() {
        InMemoryTable table = small(5);
        Engine engine = new Engine();
        assertInstanceOf(BoxedRowScan.class, engine.rowPlan(Plan.scan(table), ExecConfig.rowBoxed()));
        assertInstanceOf(RowScan.class, engine.rowPlan(Plan.scan(table), ExecConfig.rowTuned()));
        assertInstanceOf(RowSelect.class, engine.rowPlan(Plan.scan(table, "s", "id"), ExecConfig.rowTuned()));
        assertInstanceOf(RowSelect.class, engine.rowPlan(Plan.scan(table).select("v"), ExecConfig.rowTuned()));
        assertInstanceOf(RowProject.class, engine.rowPlan(Plan.scan(table).project(List.of("x"),
                List.of(Expr.col("v").binary(BinaryOp.ADD, Expr.lit(1.0)))), ExecConfig.rowTuned()));
    }

    @Test
    @DisplayName("ungrouped and grouped aggregates pick their own operators")
    void aggregates() {
        InMemoryTable table = small(10);
        Engine engine = new Engine();
        Plan ungrouped = Plan.scan(table).aggregate(List.of(), List.of(Aggregate.countStar("n")));
        Plan grouped = Plan.scan(table).aggregate(List.of("s"), List.of(Aggregate.countStar("n")));
        assertInstanceOf(VectorAggregate.class, engine.vectorPlan(ungrouped, ExecConfig.vector()));
        assertInstanceOf(VectorGroupedAggregate.class, engine.vectorPlan(grouped, ExecConfig.vector()));
        for (EngineKind kind : EngineKind.values()) {
            assertEquals(List.of(List.of(10L)), engine.execute(ungrouped, ExecConfig.of(kind)).rows());
            assertEquals(2, engine.execute(grouped, ExecConfig.of(kind)).rowCount());
        }
    }

    @Test
    @DisplayName("an empty table scans to no rows on every engine")
    void emptyTable() {
        InMemoryTable empty = InMemoryTable.of(SMALL, List.of());
        Engine engine = new Engine();
        for (EngineKind kind : EngineKind.values()) {
            assertEquals(0, engine.execute(Plan.scan(empty), ExecConfig.of(kind).batchSize(7)).rowCount());
        }
    }

    @Test
    @DisplayName("bad configs fail before anything runs")
    void refusesBadConfigs() {
        Plan plan = TpchPlans.q6(lineitem);
        Engine engine = new Engine();
        assertThrows(UnsupportedOperationException.class, () -> engine.execute(plan, ExecConfig.rowTuned().threads(4)));
        assertThrows(IllegalArgumentException.class, () -> engine.vectorPlan(plan, ExecConfig.rowTuned()));
        assertThrows(IllegalArgumentException.class, () -> engine.rowPlan(plan, ExecConfig.vector()));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().batchSize(0));
        assertThrows(IllegalArgumentException.class, () -> ExecConfig.vector().threads(0));
    }
}
