package columnar.bench;

import columnar.EngineKind;
import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.exec.row.Row;
import columnar.exec.row.RowOperator;
import columnar.exec.vec.VectorOperator;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** E1: each query on every engine, one thread, in memory. */
public final class EngineBenchmark {

    private static final String SORT = "SELECT * FROM lineitem "
            + "ORDER BY l_shipdate, l_extendedprice DESC, l_orderkey, l_linenumber";

    private EngineBenchmark() {
    }

    /** Arguments: directory, warmups, runs, then optionally one query. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 9;
        Catalog catalog = new Catalog();
        long start = System.nanoTime();
        TpchLoader.load(data, catalog, 1024);
        System.out.printf("%s, %s: %,d lineitem rows loaded in %.1f s%n", Benchmark.environment(), data,
                catalog.rowCount("lineitem"), (System.nanoTime() - start) / 1e9);
        for (Map.Entry<String, String> q : queries().entrySet()) {
            if (args.length < 4 || q.getKey().equalsIgnoreCase(args[3])) {
                compare(q.getKey(), Binder.bind(q.getValue(), catalog).plan(), warmups, runs);
            }
        }
    }

    static Map<String, String> queries() {
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("Q1", TpchPlans.Q1_SQL);
        queries.put("Q3", TpchPlans.Q3_SQL);
        queries.put("Q6", TpchPlans.Q6_SQL);
        queries.put("Q12", TpchPlans.Q12_SQL);
        queries.put("Q14", TpchPlans.Q14_SQL);
        queries.put("sort", SORT);
        queries.put("top10", SORT + " LIMIT 10");
        return queries;
    }

    private static void compare(String name, Plan plan, int warmups, int runs) {
        Engine engine = new Engine();
        List<Benchmark.Result> results = new ArrayList<>();
        for (EngineKind kind : EngineKind.values()) {
            ExecConfig config = ExecConfig.of(kind);
            results.add(Benchmark.measure(name + " " + kind, warmups, runs, name.equals("sort")
                    ? () -> kind == EngineKind.VECTOR ? checksum(engine.vectorPlan(plan, config))
                            : checksum(engine.rowPlan(plan, config))
                    : () -> Rounded.rows(engine.execute(plan, config).rows())));
        }
        Benchmark.agree(results.toArray(Benchmark.Result[]::new));
        Benchmark.Result vector = results.get(results.size() - 1);
        for (Benchmark.Result r : results) {
            System.out.printf("%s  vector is %5.2fx faster%n", r, r.relativeTo(vector));
        }
    }

    /** Order-sensitive, so equal checksums mean equal order. */
    private static long mix(long hash, long orderKey, long lineNumber) {
        return hash * 1_000_003L + orderKey * 8 + lineNumber;
    }

    /** Streams the output; boxing 6M rows would swamp the sort. */
    private static Object checksum(RowOperator sort) {
        int key = sort.schema().requireIndexOf("l_orderkey");
        int line = sort.schema().requireIndexOf("l_linenumber");
        long hash = 17;
        try (sort) {
            sort.open();
            Row row;
            while ((row = sort.next()) != null) {
                hash = mix(hash, row.getLong(key), row.getLong(line));
            }
        }
        return hash;
    }

    private static Object checksum(VectorOperator sort) {
        int key = sort.schema().requireIndexOf("l_orderkey");
        int line = sort.schema().requireIndexOf("l_linenumber");
        long hash = 17;
        try (sort) {
            sort.open();
            VectorBatch batch;
            while ((batch = sort.next()) != null) {
                LongVector orderKey = (LongVector) batch.column(key);
                LongVector lineNumber = (LongVector) batch.column(line);
                int[] sel = batch.selection();
                for (int i = 0; i < batch.selectedCount(); i++) {
                    int r = sel == null ? i : sel[i];
                    hash = mix(hash, orderKey.get(r), lineNumber.get(r));
                }
            }
        }
        return hash;
    }
}
