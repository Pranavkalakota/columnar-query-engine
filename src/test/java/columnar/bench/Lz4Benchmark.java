package columnar.bench;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.InMemoryTable;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.storage.colfile.Codec;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** LZ4 against no codec: size, decode time, Q1, Q6. */
public final class Lz4Benchmark {

    private Lz4Benchmark() {
    }

    /** Arguments: directory, warmups, runs. Deletes the files it writes. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 5;
        InMemoryTable table = InMemoryTable.load(data.resolve("lineitem.tbl"), TpchSchemas.LINEITEM,
                DelimitedOptions.tbl(), 1024);
        System.out.printf("%s, %s, %,d rows, hot cache%n", Benchmark.environment(), data, table.rowCount());
        Path none = data.resolve("lineitem-none.cqf");
        Path lz4 = data.resolve("lineitem-lz4.cqf");
        for (Map.Entry<Codec, Path> f : List.of(Map.entry(Codec.NONE, none), Map.entry(Codec.LZ4, lz4))) {
            long start = System.nanoTime();
            ColFileWriter.write(f.getValue(), table.schema(), table.batches(), ColFileWriter.DEFAULT_ROW_GROUP, null,
                    f.getKey());
            System.out.printf("%-4s file %7.1f MB, written in %.1f s%n", f.getKey(), Files.size(f.getValue()) / 1e6,
                    (System.nanoTime() - start) / 1e9);
        }
        try (ColFileReader plain = ColFileReader.open(none); ColFileReader packed = ColFileReader.open(lz4)) {
            columns(plain, packed, warmups, runs);
            queries(table, plain, packed, warmups, runs);
        } finally {
            Files.delete(none);
            Files.delete(lz4);
        }
    }

    /** Stored MB and one-thread decode time per column. */
    private static void columns(ColFileReader plain, ColFileReader packed, int warmups, int runs) {
        System.out.printf("%-16s | %8s %8s | %8s %8s %6s%n", "column", "none MB", "ms", "lz4 MB", "ms", "chunks");
        for (String column : plain.schema().names()) {
            int c = plain.schema().requireIndexOf(column);
            long plainBytes = 0;
            long packedBytes = 0;
            int compressed = 0;
            for (int g = 0; g < plain.rowGroupCount(); g++) {
                plainBytes += plain.chunk(g, c).length();
                packedBytes += packed.chunk(g, c).length();
                compressed += packed.chunk(g, c).codec() == Codec.LZ4 ? 1 : 0;
            }
            Benchmark.Result a = Benchmark.measure(column, warmups, runs, () -> scan(plain, column));
            Benchmark.Result b = Benchmark.measure(column, warmups, runs, () -> scan(packed, column));
            System.out.printf("%-16s | %8.1f %8.2f | %8.1f %8.2f %3d/%d%n", column, plainBytes / 1e6, a.medianMillis(),
                    packedBytes / 1e6, b.medianMillis(), compressed, packed.rowGroupCount());
        }
    }

    private static void queries(InMemoryTable table, ColFileReader plain, ColFileReader packed, int warmups,
            int runs) {
        Engine engine = new Engine();
        for (Map.Entry<String, String> q : List.of(Map.entry("Q6", TpchPlans.Q6_SQL), Map.entry("Q1", TpchPlans.Q1_SQL))) {
            for (int threads : new int[] {1, 8}) {
                ExecConfig config = ExecConfig.vector().threads(threads);
                Benchmark.Result[] results = new Benchmark.Result[2];
                ColFileReader[] files = {plain, packed};
                for (int f = 0; f < 2; f++) {
                    ColFileReader file = files[f];
                    Plan plan = Binder.bind(q.getValue(), new Catalog().register("lineitem", file)).plan();
                    long before = file.chunkBytesRead();
                    engine.execute(plan, config);
                    long bytes = file.chunkBytesRead() - before;
                    String name = q.getKey() + (f == 0 ? " none " : " lz4 ") + threads + "t";
                    results[f] = Benchmark.measure(name, warmups, runs,
                            () -> Rounded.rows(engine.execute(plan, config).rows()));
                    System.out.printf("%s, %.1f MB read%n", results[f], bytes / 1e6);
                }
                Benchmark.agree(results);
            }
        }
    }

    /** Reads and decodes one column from every row group. */
    private static long scan(ColFileReader file, String column) {
        long rows = 0;
        try {
            for (int g = 0; g < file.rowGroupCount(); g++) {
                rows += file.read(g, List.of(column)).rowCount();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return rows;
    }
}
