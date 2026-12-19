package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.parquet.ParquetReader;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** E6 and E7: thread scaling, and the same queries in DuckDB. */
public final class ScalingBenchmark {

    private static final int[] THREADS = {1, 2, 4, 8};
    private static final List<String> TABLES = List.of("customer", "orders", "lineitem", "part");

    private ScalingBenchmark() {
    }

    /** Arguments: directory, memory or parquet, warmups, runs, one query. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf1");
        boolean parquet = args.length > 1 && args[1].equals("parquet");
        int warmups = args.length > 2 ? Integer.parseInt(args[2]) : 5;
        int runs = args.length > 3 ? Integer.parseInt(args[3]) : 9;
        Catalog catalog = new Catalog();
        try (DuckDbOracle duck = DuckDbOracle.inMemory()) {
            if (!parquet) {
                TpchLoader.load(data, catalog, 1024);
            }
            for (String table : TABLES) {
                Path file = data.resolve(table + ".parquet");
                if (parquet) {
                    catalog.register(table, ParquetReader.open(file));
                    duck.registerParquet(table, file);
                } else {
                    duck.execute("CREATE TABLE " + table + " AS SELECT * FROM read_parquet('"
                            + DuckDbOracle.quote(file) + "')");
                }
            }
            System.out.println(Benchmark.environment() + ", " + data + (parquet ? " parquet" : " memory"));
            for (Map.Entry<String, String> q : queries().entrySet()) {
                if (args.length < 5 || q.getKey().equals(args[4])) {
                    compare(q.getKey(), q.getValue(), catalog, duck, warmups, runs);
                }
            }
        }
    }

    private static Map<String, String> queries() {
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("Q1", TpchPlans.Q1_SQL);
        queries.put("Q3", TpchPlans.Q3_SQL);
        queries.put("Q6", TpchPlans.Q6_SQL);
        queries.put("Q12", TpchPlans.Q12_SQL);
        queries.put("Q14", TpchPlans.Q14_SQL);
        queries.put("group 1.5M keys", "SELECT l_orderkey, sum(l_quantity) AS q FROM lineitem GROUP BY l_orderkey");
        queries.put("sort 0.9M rows", "SELECT l_orderkey, l_extendedprice FROM lineitem "
                + "WHERE l_shipdate < DATE '1993-01-01' ORDER BY l_extendedprice");
        queries.put("top 100", "SELECT l_orderkey, l_extendedprice FROM lineitem "
                + "ORDER BY l_extendedprice DESC LIMIT 100");
        return queries;
    }

    private static void compare(String name, String sql, Catalog catalog, DuckDbOracle duck, int warmups, int runs) {
        Engine engine = new Engine();
        Plan plan = Binder.bind(sql, catalog).plan();
        ResultTable expected = ResultTable.of(engine.execute(plan, ExecConfig.vector()));
        Benchmark.Result one = null;
        for (int threads : THREADS) {
            ExecConfig config = ExecConfig.vector().threads(threads);
            Benchmark.Result r = Benchmark.measure(name + " " + threads + "t", warmups, runs,
                    () -> engine.execute(plan, config).rowCount());
            one = one == null ? r : one;
            check(expected, ResultTable.of(engine.execute(plan, config)), true);
            System.out.printf("%s  %5.2fx faster  peak heap +%d MB%n", r, one.relativeTo(r),
                    peakGrowth(() -> engine.execute(plan, config)) >> 20);
        }
        // Fetching big results over JDBC would dominate DuckDB's time.
        if (expected.rows().size() > 1000 || name.startsWith("top")) {
            return;
        }
        for (int threads : new int[] {1, Runtime.getRuntime().availableProcessors()}) {
            duck.execute("SET threads = " + threads);
            Benchmark.Result r = Benchmark.measure(name + " duckdb " + threads + "t", warmups, runs,
                    () -> duck.query(sql));
            check(expected, (ResultTable) r.last(), false);
            System.out.printf("%s%n", r);
        }
    }

    private static void check(ResultTable expected, ResultTable actual, boolean ordered) {
        new ResultComparator().compare(expected, actual, ordered).ifPresent(diff -> {
            throw new IllegalStateException(diff);
        });
    }

    /** Heap growth over one run, uncollected garbage included. */
    private static long peakGrowth(Runnable task) {
        System.gc();
        long before = 0;
        List<MemoryPoolMXBean> pools = ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(p -> p.getType() == MemoryType.HEAP).toList();
        for (MemoryPoolMXBean pool : pools) {
            pool.resetPeakUsage();
            before += pool.getUsage().getUsed();
        }
        task.run();
        return pools.stream().mapToLong(p -> p.getPeakUsage().getUsed()).sum() - before;
    }
}
