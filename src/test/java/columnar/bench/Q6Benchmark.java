package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/** Times TPC-H Q6 on each engine, from one plan. */
public final class Q6Benchmark {

    private Q6Benchmark() {
    }

    public static void main(String[] args) throws IOException {
        Path tbl = Path.of(args.length > 0 ? args[0] : "data/sf0.1").resolve("lineitem.tbl");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 15;

        long loadStart = System.nanoTime();
        InMemoryTable table = InMemoryTable.load(tbl, TpchSchemas.LINEITEM, DelimitedOptions.tbl(), 1024);
        double loadMillis = (System.nanoTime() - loadStart) / 1_000_000.0;
        System.out.println(Benchmark.environment());
        System.out.printf("%s: %,d rows loaded in %.0f ms, %d batches%n",
                tbl, table.rowCount(), loadMillis, table.batchCount());

        Engine engine = new Engine();
        Plan plan = TpchPlans.q6(table);
        Function<EngineKind, Benchmark.Result> measure = kind -> Benchmark.measure(kind.name(), warmups, runs,
                () -> engine.execute(plan, ExecConfig.of(kind)).rows());
        Benchmark.Result boxed = measure.apply(EngineKind.ROW_BOXED);
        Benchmark.Result tuned = measure.apply(EngineKind.ROW_TUNED);
        Benchmark.Result vector = measure.apply(EngineKind.VECTOR);

        System.out.println(boxed);
        System.out.println(tuned);
        System.out.println(vector);
        Benchmark.agree(boxed, tuned, vector);
        System.out.printf("revenue %s (all three engines agree)%n", ((List<?>) ((List<?>) vector.last()).get(0)).get(0));
        System.out.printf("ROW_TUNED is %.2fx faster than ROW_BOXED%n", boxed.relativeTo(tuned));
        System.out.printf("VECTOR is %.2fx faster than ROW_TUNED%n", tuned.relativeTo(vector));
        System.out.printf("VECTOR is %.2fx faster than ROW_BOXED%n", boxed.relativeTo(vector));
    }
}
