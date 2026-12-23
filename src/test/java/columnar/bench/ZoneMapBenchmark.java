package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.exec.sort.SortKey;
import columnar.exec.vec.VectorGather;
import columnar.exec.vec.VectorOperator;
import columnar.plan.Plan;
import columnar.plan.optimizer.Optimizer;
import columnar.sql.Binder;
import columnar.storage.InMemoryTable;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.storage.colfile.ZoneMaps;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchSchemas;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** E5: zone maps on lineitem, unsorted and by ship date. */
public final class ZoneMapBenchmark {

    private ZoneMapBenchmark() {
    }

    /** Arguments: directory, warmups, runs. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 9;
        InMemoryTable table = InMemoryTable.load(data.resolve("lineitem.tbl"), TpchSchemas.LINEITEM,
                DelimitedOptions.tbl(), 1024);
        Path unsorted = data.resolve("lineitem-unsorted.cqf");
        Path sorted = data.resolve("lineitem-by-shipdate.cqf");
        ColFileWriter.write(unsorted, table);
        ColFileWriter.write(sorted, table.schema(), byShipDate(table), ColFileWriter.DEFAULT_ROW_GROUP);
        System.out.println(Benchmark.environment() + ", " + data + ", hot cache, one thread");
        Map<String, String> queries = new LinkedHashMap<>();
        queries.put("Q6, one year", EngineBenchmark.queries().get("Q6"));
        queries.put("one month", "SELECT count(*) AS n, sum(l_extendedprice) AS p FROM lineitem "
                + "WHERE l_shipdate >= DATE '1995-03-01' AND l_shipdate < DATE '1995-04-01'");
        queries.put("quantity < 2", "SELECT count(*) AS n FROM lineitem WHERE l_quantity < 2");
        try (ColFileReader a = ColFileReader.open(unsorted); ColFileReader b = ColFileReader.open(sorted)) {
            for (Map.Entry<String, String> q : queries.entrySet()) {
                List<Benchmark.Result> results = new ArrayList<>();
                for (ColFileReader file : List.of(a, b)) {
                    Plan plan = Binder.bind(q.getValue(), new Catalog().register("lineitem", file)).plan();
                    for (boolean on : new boolean[] {false, true}) {
                        String name = q.getKey() + (file == a ? ", as generated" : ", sorted") + (on ? ", maps on"
                                : ", maps off");
                        results.add(time(name, file, plan, ExecConfig.vector().zoneMaps(on), warmups, runs));
                    }
                }
                Benchmark.agree(results.toArray(Benchmark.Result[]::new));
            }
        } finally {
            Files.delete(unsorted);
            Files.delete(sorted);
        }
    }

    private static List<VectorBatch> byShipDate(InMemoryTable table) {
        List<VectorBatch> out = new ArrayList<>();
        try (VectorOperator sort = new Engine().vectorPlan(Plan.scan(table).sort(List.of(SortKey.asc("l_shipdate"))),
                ExecConfig.vector())) {
            sort.open();
            VectorBatch batch;
            while ((batch = sort.next()) != null) {
                out.add(VectorGather.compact(batch));
            }
        }
        return out;
    }

    private static Benchmark.Result time(String name, ColFileReader file, Plan plan, ExecConfig config,
            int warmups, int runs) {
        Engine engine = new Engine();
        long before = file.chunkBytesRead();
        engine.execute(plan, config);
        double mb = (file.chunkBytesRead() - before) / 1e6;
        Benchmark.Result r = Benchmark.measure(name, warmups, runs,
                () -> Rounded.rows(engine.execute(plan, config).rows()));
        System.out.printf("%s  %2d of %d groups read, %6.1f MB%n", r, groupsRead(file, plan, config),
                file.rowGroupCount(), mb);
        return r;
    }

    /** The groups the scan's own zone-map test lets through. */
    private static int groupsRead(ColFileReader file, Plan plan, ExecConfig config) {
        Plan.Filter filter = scanFilter(Optimizer.optimize(plan, Set.of()));
        int read = 0;
        for (int g = 0; g < file.rowGroupCount(); g++) {
            int group = g;
            read += !config.zoneMaps() || filter == null || ZoneMaps.mayMatch(filter.predicate(), file.schema(),
                    c -> file.stats(group, c), file.rowCount(group)) ? 1 : 0;
        }
        return read;
    }

    private static Plan.Filter scanFilter(Plan plan) {
        return switch (plan) {
            case Plan.Filter f when f.input() instanceof Plan.FileScan -> f;
            case Plan.Filter f -> scanFilter(f.input());
            case Plan.Project p -> scanFilter(p.input());
            case Plan.Aggregation x -> scanFilter(x.input());
            case Plan.Sort x -> scanFilter(x.input());
            case Plan.Limit x -> scanFilter(x.input());
            default -> null;
        };
    }
}
