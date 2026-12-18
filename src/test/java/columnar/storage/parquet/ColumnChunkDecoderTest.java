package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;

import columnar.differential.DuckDbOracle;
import columnar.vector.ColumnVector;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ColumnChunkDecoderTest {

    @TempDir
    static Path dir;
    private static DuckParquet duck;

    @BeforeAll
    static void open() {
        duck = new DuckParquet(dir);
    }

    @AfterAll
    static void close() {
        duck.close();
    }

    /** Each column of the file's one row group, decoded alone. */
    private static List<List<Object>> decode(Path file) throws IOException {
        ParquetMetadata.File meta = DuckParquet.footer(file);
        List<ParquetSchema.Leaf> leaves = ParquetSchema.leaves(meta.schema());
        ParquetMetadata.RowGroup group = meta.rowGroups().get(0);
        List<List<Object>> out = new ArrayList<>();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            for (int c = 0; c < leaves.size(); c++) {
                ParquetMetadata.Column col = group.columns().get(c);
                byte[] chunk = ParquetFooter.read(channel, col.start(), (int) col.compressedSize());
                ColumnVector v = ColumnChunkDecoder.decode(leaves.get(c), col.codec(), chunk, (int) group.numRows());
                List<Object> values = new ArrayList<>();
                for (int r = 0; r < group.numRows(); r++) {
                    values.add(v.valueAt(r));
                }
                out.add(values);
            }
        }
        return out;
    }

    private static List<Object> duckColumn(Path file, String column) {
        List<Object> out = new ArrayList<>();
        duck.duck.query("SELECT " + column + " FROM read_parquet('" + DuckDbOracle.quote(file) + "')")
                .rows().forEach(r -> out.add(r.get(0)));
        return out;
    }

    @Test
    @DisplayName("dictionary and PLAIN chunks, with and without NULLs, decode to DuckDB's values")
    void decodesChunks() throws IOException {
        Path file = duck.write("chunks", "SELECT range AS a, CASE WHEN range % 3 = 0 THEN NULL ELSE range % 40 END AS b,"
                + " CASE WHEN range % 5 = 0 THEN NULL ELSE 'k' || (range % 7) END AS s, 'x' || range AS u,"
                + " range % 2 = 0 AS t, NULL::BIGINT AS n FROM range(100000)", ", ROW_GROUP_SIZE 100000");
        List<List<Object>> got = decode(file);
        for (String[] c : new String[][] {{"a", "0"}, {"b", "1"}, {"s", "2"}, {"u", "3"}, {"t", "4"}, {"n", "5"}}) {
            List<Object> expected = duckColumn(file, c[0]);
            List<Object> actual = got.get(Integer.parseInt(c[1]));
            assertEquals(expected.size(), actual.size(), c[0]);
            for (int r = 0; r < expected.size(); r++) {
                Object e = expected.get(r);
                Object a = actual.get(r);
                if (!(e == null ? a == null : e.toString().equals(a.toString()))) {
                    assertEquals(e, a, c[0] + " row " + r);
                }
            }
        }
    }
}
