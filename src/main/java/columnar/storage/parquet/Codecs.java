package columnar.storage.parquet;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.GZIPInputStream;
import org.xerial.snappy.Snappy;

/** Page decompression: none, Snappy and gzip; others are refused. */
final class Codecs {

    private static final String[] NAMES = {"UNCOMPRESSED", "SNAPPY", "GZIP", "LZO", "BROTLI", "LZ4", "ZSTD",
        "LZ4_RAW"};

    private Codecs() {
    }

    /** The page body, little-endian, starting at position 0. */
    static ByteBuffer decompress(int codec, byte[] buf, int offset, int length, int size) throws ParquetException {
        if (codec == 0) {
            return ByteBuffer.wrap(buf, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN);
        }
        if (size < 0) {
            throw new ParquetException("a page claims " + size + " uncompressed bytes");
        }
        byte[] out = new byte[size];
        int n;
        try {
            n = switch (codec) {
                case 1 -> Snappy.uncompress(buf, offset, length, out, 0);
                case 2 -> new GZIPInputStream(new ByteArrayInputStream(buf, offset, length)).readNBytes(out, 0, size);
                default -> throw ParquetException.unsupported("codec "
                        + (codec >= 0 && codec < NAMES.length ? NAMES[codec] : "#" + codec));
            };
        } catch (ParquetException e) {
            throw e;
        } catch (IOException e) {
            throw new ParquetException("a " + NAMES[codec] + " page does not decompress: " + e.getMessage());
        }
        if (n != size) {
            throw new ParquetException("a " + NAMES[codec] + " page gave " + n + " bytes, not " + size);
        }
        return ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
    }
}
