package columnar.tpch;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.types.Schema;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Checks Q1, Q3 and Q6 against DuckDB at one scale. */
public final class TpchScaleCheck {

    private TpchScaleCheck() {
    }

    private static InMemoryTable load(Path data, String table, Schema schema) throws IOException {
        return InMemoryTable.load(data.resolve(table + ".tbl"), schema, DelimitedOptions.tbl(), 1024);
    }

    private static long usedHeap() {
        Runtime runtime = Runtime.getRuntime();
        for (int i = 0; i < 3; i++) {
            System.gc();
        }
        return runtime.totalMemory() - runtime.freeMemory();
    }

    /** Bytes this thread allocates running a plan once, warm. */
    private static long allocated(Engine engine, Plan plan, ExecConfig config) {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        engine.execute(plan, config);
        long before = threads.getCurrentThreadAllocatedBytes();
        engine.execute(plan, config);
        return threads.getCurrentThreadAllocatedBytes() - before;
    }

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf1");
        long heapBefore = usedHeap();
        long start = System.nanoTime();
        InMemoryTable customer = load(data, "customer", TpchSchemas.CUSTOMER);
        InMemoryTable orders = load(data, "orders", TpchSchemas.ORDERS);
        InMemoryTable lineitem = load(data, "lineitem", TpchSchemas.LINEITEM);
        InMemoryTable part = load(data, "part", TpchSchemas.PART);
        double loadSeconds = (System.nanoTime() - start) / 1e9;
        long heapTables = usedHeap() - heapBefore;
        System.out.printf("%s: lineitem %,d rows; four tables loaded in %.1f s, %,d MB of heap (max %,d MB)%n",
                data, lineitem.rowCount(), loadSeconds, heapTables >> 20, Runtime.getRuntime().maxMemory() >> 20);

        Map<String, Plan> plans = new LinkedHashMap<>();
        Map<String, String> sql = new LinkedHashMap<>();
        plans.put("Q1", TpchPlans.q1(lineitem));
        sql.put("Q1", TpchPlans.Q1_SQL);
        plans.put("Q3", TpchPlans.q3(customer, orders, lineitem));
        sql.put("Q3", TpchPlans.Q3_SQL);
        plans.put("Q3 every group", TpchPlans.q3Grouped(customer, orders, lineitem));
        sql.put("Q3 every group", TpchPlans.Q3_GROUPED_SQL);
        plans.put("Q6", TpchPlans.q6(lineitem));
        sql.put("Q6", TpchPlans.Q6_SQL);
        plans.put("Q12", TpchPlans.q12(orders, lineitem));
        sql.put("Q12", TpchPlans.Q12_SQL);
        plans.put("Q14", TpchPlans.q14(lineitem, part));
        sql.put("Q14", TpchPlans.Q14_SQL);

        Engine engine = new Engine();
        int failures = 0;
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            for (String table : new String[] {"customer", "orders", "lineitem", "part"}) {
                oracle.registerParquet(table, data.resolve(table + ".parquet"));
            }
            for (String name : plans.keySet()) {
                ResultTable expected = oracle.query(sql.get(name));
                for (EngineKind kind : EngineKind.values()) {
                    long t = System.nanoTime();
                    var result = engine.execute(plans.get(name), ExecConfig.of(kind));
                    double ms = (System.nanoTime() - t) / 1e6;
                    var diff = new ResultComparator().compare(expected, ResultTable.of(result),
                            !name.endsWith("every group"));
                    System.out.printf("  %-15s %-10s %,7d rows  %8.1f ms  %s%n", name, kind, result.rowCount(), ms,
                            diff.isEmpty() ? "PASS" : "FAIL " + diff.get());
                    failures += diff.isEmpty() ? 0 : 1;
                }
            }
        }
        long vectorBytes = allocated(engine, plans.get("Q6"), ExecConfig.vector());
        long tunedBytes = allocated(engine, plans.get("Q6"), ExecConfig.rowTuned());
        System.out.printf("Q6 allocation per lineitem row: VECTOR %.3f bytes, ROW_TUNED %.1f bytes%n",
                (double) vectorBytes / lineitem.rowCount(), (double) tunedBytes / lineitem.rowCount());
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILURES");
        System.exit(failures == 0 ? 0 : 1);
    }
}
