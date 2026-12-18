package columnar.storage.parquet;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.Arrays;

/** Finds and decodes the footer: PAR1, metadata, length, PAR1. */
public final class ParquetFooter {

    private static final byte[] MAGIC = {'P', 'A', 'R', '1'};
    private static final byte[] ENCRYPTED = {'P', 'A', 'R', 'E'};

    private ParquetFooter() {
    }

    public static ParquetMetadata.File read(FileChannel channel) throws IOException {
        long size = channel.size();
        if (size < 12) {
            throw new ParquetException("a " + size + "-byte file is too short to be Parquet");
        }
        byte[] tail = read(channel, size - 8, 8);
        if (Arrays.equals(Arrays.copyOfRange(tail, 4, 8), ENCRYPTED)) {
            throw ParquetException.unsupported("encrypted footer");
        }
        if (!Arrays.equals(read(channel, 0, 4), MAGIC) || !Arrays.equals(Arrays.copyOfRange(tail, 4, 8), MAGIC)) {
            throw new ParquetException("not a Parquet file: PAR1 is missing at the start or end");
        }
        int length = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (length < 0 || length > size - 12) {
            throw new ParquetException("footer length " + length + " does not fit a " + size + "-byte file");
        }
        byte[] footer = read(channel, size - 8 - length, length);
        return ParquetMetadata.file(new ThriftCompactReader(footer, 0, length).readStruct());
    }

    static byte[] read(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new ParquetException("file ends before byte " + (position + length));
            }
        }
        return buffer.array();
    }
}
