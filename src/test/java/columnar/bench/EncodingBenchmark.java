package columnar.bench;

import columnar.storage.InMemoryTable;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.storage.colfile.Encoding;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchSchemas;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** E4: size and scan time per column, under each encoding. */
public final class EncodingBenchmark {

    private EncodingBenchmark() {
    }

    /** Arguments: directory, warmups, runs. Leaves lineitem.cqf behind. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 5;
        InMemoryTable table = InMemoryTable.load(data.resolve("lineitem.tbl"), TpchSchemas.LINEITEM,
                DelimitedOptions.tbl(), 1024);
        System.out.printf("%s, %s, %,d rows, hot cache, one thread%n", Benchmark.environment(), data,
                table.rowCount());
        List<String> modes = List.of("PLAIN", "DICTIONARY", "RLE", "smallest");
        List<ColFileReader> files = new ArrayList<>();
        for (String mode : modes) {
            Encoding only = mode.equals("smallest") ? null : Encoding.valueOf(mode);
            Path file = data.resolve(only == null ? "lineitem.cqf" : "lineitem-" + mode.toLowerCase() + ".cqf");
            long start = System.nanoTime();
            ColFileWriter.write(file, table.schema(), table.batches(), ColFileWriter.DEFAULT_ROW_GROUP, only);
            System.out.printf("%-10s file %7.1f MB, written in %.1f s%n", mode, Files.size(file) / 1e6,
                    (System.nanoTime() - start) / 1e9);
            files.add(ColFileReader.open(file));
        }
        System.out.printf("%-16s", "column");
        modes.forEach(m -> System.out.printf(" | %-10s %6s %8s %5s", m, "MB", "ms", "used"));
        System.out.println();
        for (String column : table.schema().names()) {
            System.out.printf("%-16s", column);
            for (int f = 0; f < files.size(); f++) {
                ColFileReader file = files.get(f);
                int c = file.schema().requireIndexOf(column);
                String label = f == files.size() - 1 ? encodings(file, c) : modes.get(f);
                long bytes = 0;
                int used = 0;
                for (int g = 0; g < file.rowGroupCount(); g++) {
                    bytes += file.chunk(g, c).length();
                    used += file.chunk(g, c).encoding().name().equals(label) ? 1 : 0;
                }
                Benchmark.Result r = Benchmark.measure(column, warmups, runs, () -> scan(file, column));
                System.out.printf(" | %-10s %6.1f %8.2f %2d/%d", label, bytes / 1e6, r.medianMillis(), used,
                        file.rowGroupCount());
            }
            System.out.println();
        }
        for (int f = 0; f < files.size(); f++) {
            files.get(f).close();
            if (f < files.size() - 1) {
                Files.delete(data.resolve("lineitem-" + modes.get(f).toLowerCase() + ".cqf"));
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

    /** The encoding most of a column's chunks chose. */
    private static String encodings(ColFileReader file, int c) {
        int[] counts = new int[Encoding.values().length];
        for (int g = 0; g < file.rowGroupCount(); g++) {
            counts[file.chunk(g, c).encoding().ordinal()]++;
        }
        int best = 0;
        for (int e = 1; e < counts.length; e++) {
            best = counts[e] > counts[best] ? e : best;
        }
        return Encoding.values()[best].name();
    }
}
