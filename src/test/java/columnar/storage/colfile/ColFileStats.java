package columnar.storage.colfile;

import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchSchemas;
import columnar.vector.ColumnVector;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Writes lineitem as a colfile and reports each column's compression. */
public final class ColFileStats {

    private ColFileStats() {
    }

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        Path tbl = data.resolve("lineitem.tbl");
        Path file = data.resolve("lineitem.cqf");
        InMemoryTable table = InMemoryTable.load(tbl, TpchSchemas.LINEITEM, DelimitedOptions.tbl(), 1024);
        long start = System.nanoTime();
        ColFileWriter.write(file, table);
        double writeSeconds = (System.nanoTime() - start) / 1e9;
        System.out.printf("%s: %,d rows, .tbl %,d MB, colfile %,d MB, written in %.1f s%n", data, table.rowCount(),
                Files.size(tbl) >> 20, Files.size(file) >> 20, writeSeconds);
        System.out.printf("%-16s %-8s %10s %10s %7s  %s%n", "column", "type", "plain MB", "stored MB", "ratio",
                "chunks by encoding");
        long plainTotal = 0;
        long storedTotal = 0;
        try (ColFileReader reader = ColFileReader.open(file)) {
            for (int c = 0; c < reader.schema().size(); c++) {
                String name = reader.schema().field(c).name();
                long plain = 0;
                long stored = 0;
                Map<Encoding, Integer> used = new EnumMap<>(Encoding.class);
                for (int g = 0; g < reader.rowGroupCount(); g++) {
                    ChunkMeta chunk = reader.chunk(g, c);
                    ColumnVector v = reader.read(g, List.of(name)).column(0);
                    plain += Plain.encode(v, reader.rowCount(g), chunk.stats().nullCount()).length;
                    stored += chunk.length();
                    used.merge(chunk.encoding(), 1, Integer::sum);
                }
                plainTotal += plain;
                storedTotal += stored;
                System.out.printf("%-16s %-8s %10.1f %10.1f %6.1fx  %s%n", name, reader.schema().type(c),
                        plain / 1048576.0, stored / 1048576.0, (double) plain / stored, used);
            }
        }
        System.out.printf("%-16s %-8s %10.1f %10.1f %6.1fx%n", "all columns", "", plainTotal / 1048576.0,
                storedTotal / 1048576.0, (double) plainTotal / storedTotal);
    }
}
