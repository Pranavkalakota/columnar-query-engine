package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.plan.optimizer.Optimizer;
import columnar.sql.Binder;
import columnar.storage.colfile.ColFileReader;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Times SQL queries with all rules on, all off, and each one off. */
public final class OptimizerBenchmark {

    private OptimizerBenchmark() {
    }

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 7;
        Catalog catalog = new Catalog();
        TpchLoader.load(data, catalog, 1024);
        System.out.println(Benchmark.environment() + ", " + data);

        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("Q1", TpchPlans.Q1_SQL);
        queries.put("Q3", TpchPlans.Q3_SQL);
        queries.put("Q6", TpchPlans.Q6_SQL);
        queries.put("Q12", TpchPlans.Q12_SQL);
        queries.put("Q14", TpchPlans.Q14_SQL);
        Map<String, Set<String>> variants = new LinkedHashMap<>();
        variants.put("all on", Set.of());
        variants.put("all off", Set.copyOf(Optimizer.names()));
        Optimizer.names().forEach(rule -> variants.put(rule + " off", Set.of(rule)));

        Engine engine = new Engine();
        for (Map.Entry<String, String> q : queries.entrySet()) {
            Plan plan = Binder.bind(q.getValue(), catalog).plan();
            List<Benchmark.Result> results = new ArrayList<>();
            for (Map.Entry<String, Set<String>> v : variants.entrySet()) {
                ExecConfig config = ExecConfig.vector().withRulesOff(v.getValue());
                results.add(Benchmark.measure(q.getKey() + " " + v.getKey(), warmups, runs,
                        () -> rounded(engine.execute(plan, config).rows())));
            }
            Benchmark.agree(results.toArray(Benchmark.Result[]::new));
            results.forEach(r -> System.out.printf("%s  (%.2fx all on)%n", r, r.relativeTo(results.get(0))));
        }
        Path file = data.resolve("lineitem.cqf");
        if (file.toFile().exists()) {
            bytesRead(engine, catalog, file, warmups, runs);
        }
    }

    /** SQL over the colfile, scanning every column unless pruned. */
    private static void bytesRead(Engine engine, Catalog catalog, Path path, int warmups, int runs)
            throws IOException {
        try (ColFileReader file = ColFileReader.open(path)) {
            for (String sql : List.of(TpchPlans.Q6_SQL, TpchPlans.Q1_SQL)) {
                Plan plan = onFile(Binder.bind(sql, catalog).plan(), file);
                for (boolean prune : new boolean[] {true, false}) {
                    ExecConfig config = ExecConfig.vector().rule("prune", prune);
                    long before = file.chunkBytesRead();
                    engine.execute(plan, config);
                    long bytes = file.chunkBytesRead() - before;
                    Benchmark.Result r = Benchmark.measure((sql == TpchPlans.Q6_SQL ? "Q6" : "Q1") + " colfile prune "
                            + (prune ? "on" : "off"), warmups, runs, () -> rounded(engine.execute(plan, config).rows()));
                    System.out.printf("%s, %.1f MB read%n", r, bytes / 1e6);
                }
            }
        }
    }

    private static Plan onFile(Plan plan, ColFileReader file) {
        return switch (plan) {
            case Plan.Scan s -> new Plan.FileScan(file, s.columns());
            case Plan.Filter f -> new Plan.Filter(onFile(f.input(), file), f.predicate());
            case Plan.Project p -> new Plan.Project(onFile(p.input(), file), p.names(), p.expressions());
            case Plan.Aggregation a -> new Plan.Aggregation(onFile(a.input(), file), a.keys(), a.aggregates());
            case Plan.Sort s -> new Plan.Sort(onFile(s.input(), file), s.keys());
            case Plan.Limit l -> new Plan.Limit(onFile(l.input(), file), l.count());
            default -> throw new IllegalArgumentException("one table only");
        };
    }

    /** Join order moves the last bits of float sums, so compare at 9 digits. */
    private static List<String> rounded(List<List<Object>> rows) {
        List<String> out = new ArrayList<>(rows.size());
        for (List<Object> row : rows) {
            StringBuilder line = new StringBuilder();
            for (Object v : row) {
                line.append(v instanceof Double d ? String.format("%.9g", d) : String.valueOf(v)).append('|');
            }
            out.add(line.toString());
        }
        out.sort(null);
        return out;
    }
}
