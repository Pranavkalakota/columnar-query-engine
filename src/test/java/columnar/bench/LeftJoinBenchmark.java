package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.cli.PlanPrinter;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultTable;
import columnar.plan.Plan;
import columnar.plan.optimizer.Optimizer;
import columnar.sql.Binder;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Q13's counts as a LEFT JOIN, against the same inner join. */
public final class LeftJoinBenchmark {

    private LeftJoinBenchmark() {
    }

    /** Arguments: directory, warmups, runs. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 9;
        Catalog catalog = new Catalog();
        TpchLoader.load(data, catalog, 1024);
        System.out.println(Benchmark.environment() + ", " + data + ", in memory");
        String left = TpchPlans.Q13_COUNTS_SQL;
        String inner = left.replace("LEFT JOIN", "JOIN");
        try (DuckDbOracle duck = DuckDbOracle.inMemory()) {
            for (String table : List.of("customer", "orders")) {
                duck.execute("CREATE TABLE " + table + " AS SELECT * FROM read_parquet('"
                        + DuckDbOracle.quote(data.resolve(table + ".parquet")) + "')");
            }
            compare("left", left, catalog, duck, warmups, runs);
            compare("inner", inner, catalog, duck, warmups, runs);
        }
    }

    private static void compare(String name, String sql, Catalog catalog, DuckDbOracle duck, int warmups,
            int runs) {
        Engine engine = new Engine();
        Plan plan = Binder.bind(sql, catalog).plan();
        System.out.print(PlanPrinter.print(Optimizer.optimize(plan, Set.of()), catalog));
        List<Benchmark.Result> results = new ArrayList<>();
        for (EngineKind kind : EngineKind.values()) {
            ExecConfig config = ExecConfig.of(kind);
            results.add(Benchmark.measure(name + " " + kind, warmups, runs,
                    () -> Rounded.rows(engine.execute(plan, config).rows())));
        }
        Benchmark.agree(results.toArray(Benchmark.Result[]::new));
        Benchmark.Result vector = results.get(results.size() - 1);
        for (Benchmark.Result r : results) {
            System.out.printf("%s  vector is %5.2fx faster%n", r, r.relativeTo(vector));
        }
        ExecConfig eight = ExecConfig.vector().threads(8);
        Benchmark.Result threaded = Benchmark.measure(name + " VECTOR 8t", warmups, runs,
                () -> Rounded.rows(engine.execute(plan, eight).rows()));
        Benchmark.agree(vector, threaded);
        System.out.printf("%s  %5.2fx faster than 1t%n", threaded, vector.relativeTo(threaded));
        // DuckDB sums the rows rather than send 150,000 over JDBC.
        String summed = "SELECT count(*) AS n, sum(c_count) AS s FROM (" + sql + ")";
        long expected = engine.execute(plan, ExecConfig.vector()).rows().stream()
                .mapToLong(row -> ((Number) row.get(1)).longValue()).sum();
        for (int threads : new int[] {1, Runtime.getRuntime().availableProcessors()}) {
            duck.execute("SET threads = " + threads);
            Benchmark.Result r = Benchmark.measure(name + " duckdb " + threads + "t", warmups, runs,
                    () -> duck.query(summed));
            Object sum = ((ResultTable) r.last()).rows().get(0).get(1);
            if (((Number) sum).longValue() != expected) {
                throw new IllegalStateException("DuckDB counted " + sum + " orders, this engine " + expected);
            }
            System.out.println(r);
        }
    }
}
