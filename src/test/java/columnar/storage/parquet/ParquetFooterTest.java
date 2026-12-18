package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParquetFooterTest {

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

    @Test
    @DisplayName("row counts, row groups and column paths come from the footer")
    void readsDuckDbFooter() throws IOException {
        Path file = duck.write("t", "SELECT range AS a, 'x' || range AS d FROM range(5000)", ", ROW_GROUP_SIZE 2048");
        ParquetMetadata.File f = DuckParquet.footer(file);
        assertEquals(5000, f.numRows());
        assertTrue(f.rowGroups().size() >= 2, "row groups: " + f.rowGroups().size());
        assertEquals(5000, f.rowGroups().stream().mapToLong(ParquetMetadata.RowGroup::numRows).sum());
        assertTrue(f.createdBy().startsWith("DuckDB"), f.createdBy());
        assertEquals(List.of("d"), f.rowGroups().get(0).columns().get(1).path());
        assertEquals(List.of("duckdb_schema", "a", "d"), f.schema().stream().map(ParquetMetadata.SchemaElement::name)
                .toList());
    }

    @Test
    @DisplayName("missing magic, a lying length and a short file are errors")
    void corruptFooters() throws IOException {
        byte[] bytes = Files.readAllBytes(duck.write("good", "SELECT 1 AS a", ""));
        byte[] badMagic = bytes.clone();
        badMagic[0] = 'X';
        byte[] badLength = bytes.clone();
        badLength[bytes.length - 6] = 0x7f;
        byte[] encrypted = bytes.clone();
        encrypted[bytes.length - 1] = 'E';
        for (byte[] b : List.of(badMagic, badLength, encrypted, new byte[] {'P', 'A', 'R', '1'})) {
            Path file = Files.write(dir.resolve("corrupt.parquet"), b);
            assertThrows(ParquetException.class, () -> DuckParquet.footer(file));
        }
    }
}
