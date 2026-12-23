package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParquetSchemaTest {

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

    private static ParquetSchema.Leaf[] leaves(String select) throws IOException {
        Path file = duck.write("s" + Integer.toHexString(select.hashCode()), select, "");
        return ParquetSchema.leaves(DuckParquet.footer(file).schema()).toArray(ParquetSchema.Leaf[]::new);
    }

    @Test
    @DisplayName("each supported type maps to the engine type DuckDB would read")
    void mapsTypes() throws IOException {
        ParquetSchema.Leaf[] l = leaves("SELECT 1::BIGINT AS a, 1::INTEGER AS b, 1::DOUBLE AS c, 'x' AS d,"
                + " DATE '2020-01-01' AS e, true AS f, 1::REAL AS g, 1::SMALLINT AS h, 1::UTINYINT AS i");
        assertEquals("(a INT64, b INT32, c DOUBLE, d VARCHAR, e DATE, f BOOLEAN, g DOUBLE, h INT32, i INT32)",
                ParquetSchema.schema(List.of(l)).toString());
        assertEquals(ParquetSchema.FLOAT, l[6].physical());
        assertTrue(l[0].optional());
    }

    @Test
    @DisplayName("a DECIMAL stored as INT64 keeps its scale")
    void mapsDecimals() throws IOException {
        ParquetSchema.Leaf[] l = leaves("SELECT 1.5::DECIMAL(15, 2) AS p, 2::DECIMAL(18, 0) AS q");
        assertEquals("(p DECIMAL(18,2), q DECIMAL(18,0))", ParquetSchema.schema(List.of(l)).toString());
    }

    @Test
    @DisplayName("nested, narrow or wide decimal, timestamp, blob and wide unsigned columns are refused by name")
    void refusesUnsupportedTypes() {
        for (String[] c : List.of(new String[] {"SELECT [1, 2] AS l", "nested type"},
                new String[] {"SELECT {'a': 1} AS s", "nested type"},
                new String[] {"SELECT 1.5::DECIMAL(4, 2) AS d", "unsupported: INT32"},
                new String[] {"SELECT 1.5::DECIMAL(38, 2) AS d", "unsupported: FIXED_LEN_BYTE_ARRAY"},
                new String[] {"SELECT TIMESTAMP '2020-01-01' AS t", "unsupported: INT64"},
                new String[] {"SELECT '\\x00'::BLOB AS b", "unsupported: BYTE_ARRAY"},
                new String[] {"SELECT 4000000000::UINTEGER AS u", "unsupported: INT32"})) {
            ParquetException e = assertThrows(ParquetException.class, () -> leaves(c[0]));
            assertTrue(e.getMessage().contains(c[1]) && e.getMessage().contains("column"), c[0] + ": " + e.getMessage());
        }
    }
}
