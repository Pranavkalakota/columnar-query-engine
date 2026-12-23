package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.expr.vec.Simd;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Run twice, with and without -Dcolumnar.scalar=true, to compare. */
public final class SimdBenchmark {

    private SimdBenchmark() {
    }

    /** Arguments: directory, warmups, runs. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 9;
        Catalog catalog = new Catalog();
        TpchLoader.load(data, catalog, ExecConfig.DEFAULT_BATCH_SIZE);
        String mode = Simd.ON ? "simd" : "scalar";
        System.out.println(Benchmark.environment() + ", " + data + ", in memory, " + mode);
        Map<String, String> queries = new LinkedHashMap<>();
        // One dense filter that keeps about 70% of rows.
        queries.put("filter", "SELECT count(*) FROM lineitem WHERE l_shipdate >= DATE '1994-01-01'");
        queries.put("Q6", TpchPlans.Q6_SQL);
        queries.put("Q1", TpchPlans.Q1_SQL);
        for (Map.Entry<String, String> q : queries.entrySet()) {
            Plan plan = Binder.bind(q.getValue(), catalog).plan();
            for (int threads : new int[] {1, 8}) {
                ExecConfig config = ExecConfig.vector().threads(threads);
                System.out.println(Benchmark.measure(q.getKey() + " " + mode + " " + threads + "t", warmups, runs,
                        () -> Rounded.rows(new Engine().execute(plan, config).rows())));
            }
        }
    }
}
