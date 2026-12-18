package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultTable;
import columnar.sql.Binder;
import columnar.storage.parquet.ParquetReader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** E8: Parquet scan throughput, this reader against DuckDB's. */
public final class ParquetBenchmark {

    private ParquetBenchmark() {
    }

    public static void main(String[] args) throws IOException {
        Path file = Path.of(args.length > 0 ? args[0] : "data/sf1/lineitem.parquet");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 7;
        System.out.println(Benchmark.environment() + ", " + file + ", hot cache");
        try (ParquetReader reader = ParquetReader.open(file); DuckDbOracle duck = DuckDbOracle.inMemory()) {
            List<String> all = reader.schema().names();
            long rows = 0;
            for (int g = 0; g < reader.rowGroupCount(); g++) {
                rows += reader.rowCount(g);
            }
            decodeOnly(reader, all, rows, warmups, runs);
            decodeOnly(reader, List.of("l_quantity"), rows, warmups, runs);

            Catalog catalog = new Catalog().register("lineitem", reader);
            duck.registerParquet("lineitem", file);
            Map<String, String> queries = new LinkedHashMap<>();
            queries.put("sum 1 column", "SELECT sum(l_quantity) AS s FROM lineitem");
            queries.put("min all 16", "SELECT " + String.join(", ", all.stream().map(c -> "min(" + c + ")").toList())
                    + " FROM lineitem");
            queries.put("Q6", TpchPlans.Q6_SQL);
            queries.put("Q1", TpchPlans.Q1_SQL);
            Engine engine = new Engine();
            for (Map.Entry<String, String> q : queries.entrySet()) {
                var plan = Binder.bind(q.getValue(), catalog).plan();
                long before = reader.chunkBytesRead();
                engine.execute(plan, ExecConfig.vector());
                double mb = (reader.chunkBytesRead() - before) / 1e6;
                List<Benchmark.Result> results = new ArrayList<>();
                results.add(Benchmark.measure(q.getKey() + " ours", warmups, runs,
                        () -> rounded(ResultTable.of(engine.execute(plan, ExecConfig.vector())))));
                for (int threads : new int[] {1, Runtime.getRuntime().availableProcessors()}) {
                    duck.execute("SET threads = " + threads);
                    results.add(Benchmark.measure(q.getKey() + " duckdb " + threads + "t", warmups, runs,
                            () -> rounded(duck.query(q.getValue()))));
                }
                Benchmark.agree(results.toArray(Benchmark.Result[]::new));
                for (Benchmark.Result r : results) {
                    System.out.printf("%s  %6.1f M rows/s  %7.1f MB/s  (%.2fx ours)%n", r,
                            rows / r.medianMillis() / 1e3, mb / r.medianMillis() * 1e3, r.relativeTo(results.get(0)));
                }
            }
        }
    }

    /** Decoding alone: every row group, the named columns, no operators. */
    private static void decodeOnly(ParquetReader reader, List<String> columns, long rows, int warmups, int runs) {
        long before = reader.chunkBytesRead();
        Benchmark.Result r = Benchmark.measure("decode " + columns.size() + " col", warmups, runs, () -> {
            long n = 0;
            try {
                for (int g = 0; g < reader.rowGroupCount(); g++) {
                    n += reader.read(g, columns).rowCount();
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return n;
        });
        double mb = (reader.chunkBytesRead() - before) / (double) (warmups + runs) / 1e6;
        System.out.printf("%s  %6.1f M rows/s  %7.1f MB/s  (%.1f MB compressed)%n", r,
                rows / r.medianMillis() / 1e3, mb / r.medianMillis() * 1e3, mb);
    }

    /** Float sums differ in their last bits by summation order. */
    private static List<String> rounded(ResultTable table) {
        List<String> out = new ArrayList<>();
        for (List<Object> row : table.rows()) {
            StringBuilder line = new StringBuilder();
            for (Object v : row) {
                line.append(v instanceof Double d ? String.format("%.9g", d)
                        : v instanceof Number n ? String.valueOf(n.longValue()) : String.valueOf(v)).append('|');
            }
            out.add(line.toString());
        }
        return out;
    }
}
