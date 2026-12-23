package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.tpch.TpchLoader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** E2: the vector engine at batch sizes 1 to 16,384. */
public final class BatchSizeBenchmark {

    private static final int[] SIZES = {1, 16, 64, 256, 1024, 4096, 16_384};

    private BatchSizeBenchmark() {
    }

    /** Arguments: directory, warmups, runs. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 5;
        Catalog catalog = new Catalog();
        TpchLoader.load(data, catalog, 1024);
        System.out.println(Benchmark.environment() + ", " + data + ", VECTOR, one thread");
        for (String name : List.of("Q1", "Q6", "Q3")) {
            Plan plan = Binder.bind(EngineBenchmark.queries().get(name), catalog).plan();
            Benchmark.Result best = null;
            Benchmark.Result[] results = new Benchmark.Result[SIZES.length];
            for (int i = 0; i < SIZES.length; i++) {
                // A fresh engine drops the last size's table copies.
                Engine engine = new Engine();
                ExecConfig config = ExecConfig.vector().batchSize(SIZES[i]);
                results[i] = Benchmark.measure(name + " batch " + SIZES[i], warmups, runs,
                        () -> Rounded.rows(engine.execute(plan, config).rows()));
                best = best == null || results[i].median() < best.median() ? results[i] : best;
            }
            Benchmark.agree(results);
            for (Benchmark.Result r : results) {
                System.out.printf("%s  %5.2fx the fastest%n", r, r.relativeTo(best));
            }
        }
    }
}
