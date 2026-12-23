package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.exec.agg.Aggregate;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.RowGroupFile;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.parquet.ParquetReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** E3: bytes and time reading 2 columns or all 16. */
public final class ProjectionBenchmark {

    private static final String SQL = "SELECT sum(l_quantity) AS q, sum(l_extendedprice) AS p FROM lineitem";

    private ProjectionBenchmark() {
    }

    /** Arguments: directory, warmups, runs. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 9;
        System.out.println(Benchmark.environment() + ", " + data + ", hot cache, one thread");
        try (ColFileReader col = ColFileReader.open(data.resolve("lineitem.cqf"));
                ParquetReader parquet = ParquetReader.open(data.resolve("lineitem.parquet"))) {
            for (RowGroupFile file : List.of(col, parquet)) {
                String kind = file == col ? "colfile" : "parquet";
                Plan plan = Binder.bind(SQL, new Catalog().register("lineitem", file)).plan();
                Benchmark.Result two = time(kind + " 2 of 16", file, plan, ExecConfig.vector(), warmups, runs);
                Benchmark.Result all = time(kind + " all 16", file, plan, ExecConfig.vector().rule("prune", false),
                        warmups, runs);
                Benchmark.agree(two, all);
                System.out.printf("%s: projection is %.2fx faster%n", kind, all.relativeTo(two));
                List<String> names = file.schema().names();
                for (int k : new int[] {1, 2, 4, 8, 16}) {
                    Plan count = new Plan.FileScan(file, names.subList(0, k))
                            .aggregate(List.of(), List.of(Aggregate.countStar("n")));
                    time(kind + " first " + k, file, count, ExecConfig.vector().rule("prune", false), warmups, runs);
                }
            }
        }
    }

    private static Benchmark.Result time(String name, RowGroupFile file, Plan plan, ExecConfig config,
            int warmups, int runs) {
        Engine engine = new Engine();
        long before = file.chunkBytesRead();
        engine.execute(plan, config);
        double mb = (file.chunkBytesRead() - before) / 1e6;
        Benchmark.Result r = Benchmark.measure(name, warmups, runs,
                () -> Rounded.rows(engine.execute(plan, config).rows()));
        System.out.printf("%s  %7.1f MB read%n", r, mb);
        return r;
    }
}
