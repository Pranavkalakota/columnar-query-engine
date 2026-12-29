package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Joins with the late rule on and off. */
public final class LateBenchmark {

    private LateBenchmark() {
    }

    /** Arguments: directory, warmups, runs. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 9;
        Catalog catalog = new Catalog();
        TpchLoader.load(data, catalog, 1024);
        System.out.println(Benchmark.environment() + ", " + data + ", in memory");
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("Q13 left", TpchPlans.Q13_COUNTS_SQL);
        queries.put("Q3", TpchPlans.Q3_SQL);
        queries.put("Q12", TpchPlans.Q12_SQL);
        queries.put("Q14", TpchPlans.Q14_SQL);
        Engine engine = new Engine();
        for (Map.Entry<String, String> q : queries.entrySet()) {
            Plan plan = Binder.bind(q.getValue(), catalog).plan();
            for (ExecConfig base : new ExecConfig[] {ExecConfig.of(EngineKind.ROW_TUNED), ExecConfig.vector(),
                    ExecConfig.vector().threads(8)}) {
                String name = q.getKey() + " " + base.engine() + " " + base.threads() + "t";
                Benchmark.Result off = Benchmark.measure(name + " late off", warmups, runs,
                        () -> Rounded.rows(engine.execute(plan, base.rule("late", false)).rows()));
                Benchmark.Result on = Benchmark.measure(name + " late on", warmups, runs,
                        () -> Rounded.rows(engine.execute(plan, base).rows()));
                Benchmark.agree(off, on);
                System.out.println(off);
                System.out.printf("%s  %5.2fx faster%n", on, off.relativeTo(on));
            }
        }
    }
}
