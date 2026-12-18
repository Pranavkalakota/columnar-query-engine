package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.xerial.snappy.Snappy;

class CodecsTest {

    @Test
    @DisplayName("snappy and gzip pages decompress; none is a view; others are named")
    void codecs() throws IOException {
        byte[] page = "parquet page parquet page parquet page".repeat(50).getBytes(StandardCharsets.UTF_8);
        byte[] snappy = Snappy.compress(page);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write(page);
        }
        for (Object[] c : new Object[][] {{1, snappy}, {2, gz.toByteArray()}, {0, page}}) {
            byte[] in = (byte[]) c[1];
            ByteBuffer out = Codecs.decompress((Integer) c[0], in, 0, in.length, page.length);
            byte[] got = new byte[out.remaining()];
            out.get(got);
            assertTrue(Arrays.equals(page, got), "codec " + c[0]);
        }
        assertEquals("unsupported: codec ZSTD", assertThrows(ParquetException.class,
                () -> Codecs.decompress(6, snappy, 0, snappy.length, page.length)).getMessage());
        assertEquals("unsupported: codec #9", assertThrows(ParquetException.class,
                () -> Codecs.decompress(9, snappy, 0, snappy.length, page.length)).getMessage());
        assertThrows(ParquetException.class, () -> Codecs.decompress(1, snappy, 0, snappy.length, page.length + 1));
        assertThrows(ParquetException.class, () -> Codecs.decompress(1, page, 0, 40, 100));
    }
}
