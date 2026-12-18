package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.differential.ResultComparator;
import columnar.differential.ResultTable;
import columnar.plan.Plan;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ParquetReaderTest {

    /** Every type, with NULLs at different rates, over several row groups. */
    static final String MIXED = "SELECT range AS id, CASE WHEN range % 7 = 0 THEN NULL ELSE range * 3 END AS a,"
            + " (range % 1000)::INTEGER AS b, CASE WHEN range % 5 = 0 THEN NULL ELSE range / 7.0 END AS c,"
            + " CASE WHEN range % 3 = 0 THEN NULL ELSE 'v' || (range % 50) END AS d, 'unique-' || range AS e,"
            + " DATE '1992-01-01' + (range % 2500)::INTEGER AS f, CASE WHEN range % 11 = 0 THEN NULL"
            + " ELSE range % 2 = 0 END AS g, (range % 9)::REAL / 4 AS h, NULL::INTEGER AS all_null,"
            + " CASE WHEN range % 4 = 0 THEN 'é ☃ ' || range ELSE '' END AS u FROM range(30000)";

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

    static void assertSameAsDuckDb(Path file) throws IOException {
        ResultTable expected = duck.duck.query("SELECT * FROM read_parquet('" + columnar.differential.DuckDbOracle
                .quote(file) + "')");
        try (ParquetReader reader = ParquetReader.open(file)) {
            for (int batch : new int[] {7, 1024}) {
                var result = new Engine().execute(Plan.scan(reader), ExecConfig.vector().batchSize(batch));
                var diff = new ResultComparator().compare(expected, ResultTable.of(result), true);
                assertTrue(diff.isEmpty(), file.getFileName() + " batch " + batch + ": " + diff.orElse(""));
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"uncompressed", "snappy", "gzip"})
    @DisplayName("every value of every type matches DuckDB reading the same file")
    void matchesDuckDb(String codec) throws IOException {
        assertSameAsDuckDb(duck.write("mixed-" + codec, MIXED, ", COMPRESSION '" + codec + "', ROW_GROUP_SIZE 8192"));
    }

    @Test
    @DisplayName("one big row group spans several data pages per chunk")
    void manyPages() throws IOException {
        Path file = duck.write("big", MIXED.replace("range(30000)", "range(400000)"), ", ROW_GROUP_SIZE 400000");
        try (ParquetReader reader = ParquetReader.open(file)) {
            assertEquals(1, reader.rowGroupCount());
        }
        assertSameAsDuckDb(file);
    }

    @Test
    @DisplayName("an empty file has a schema and no rows")
    void empty() throws IOException {
        assertSameAsDuckDb(duck.write("empty", MIXED + " WHERE false", ""));
    }

    @Test
    @DisplayName("a codec this reader lacks is named, not misread")
    void zstdIsRefused() throws IOException {
        Path file = duck.write("zstd", MIXED, ", COMPRESSION 'zstd'");
        try (ParquetReader reader = ParquetReader.open(file)) {
            ParquetException e = assertThrows(ParquetException.class, () -> reader.read(0, reader.schema().names()));
            assertEquals("unsupported: codec ZSTD", e.getMessage());
        }
    }

    @Test
    @DisplayName("a file cut short or with a lying chunk is an error")
    void corruptFiles() throws IOException {
        Path good = duck.write("whole", "SELECT range AS a FROM range(5000)", "");
        byte[] bytes = java.nio.file.Files.readAllBytes(good);
        ParquetMetadata.Column col = DuckParquet.footer(good).rowGroups().get(0).columns().get(0);
        byte[] scrambled = bytes.clone();
        for (long i = col.start() + 20; i < col.start() + col.compressedSize() - 4; i++) {
            scrambled[(int) i] ^= 0x5a;
        }
        Path file = java.nio.file.Files.write(dir.resolve("scrambled.parquet"), scrambled);
        try (ParquetReader reader = ParquetReader.open(file)) {
            assertThrows(ParquetException.class, () -> reader.read(0, List.of("a")));
        }
        Path cut = java.nio.file.Files.write(dir.resolve("cut.parquet"), java.util.Arrays.copyOf(bytes, 100));
        assertThrows(ParquetException.class, () -> ParquetReader.open(cut));
    }
}
