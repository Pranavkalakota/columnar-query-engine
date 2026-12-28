package columnar.storage.colfile;

import columnar.storage.RowGroupFile;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32C;

/** Reads chosen column chunks of a colfile by position. */
public final class ColFileReader implements RowGroupFile {

    private static final int TAIL = 8;

    private final FileChannel channel;
    private final Footer footer;
    private final AtomicLong chunkBytesRead = new AtomicLong();

    private ColFileReader(FileChannel channel, Footer footer) {
        this.channel = channel;
        this.footer = footer;
    }

    public static ColFileReader open(Path file) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            return new ColFileReader(channel, readFooter(channel));
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    private static Footer readFooter(FileChannel channel) throws IOException {
        long size = channel.size();
        int magic = ColFileWriter.MAGIC.length;
        if (size < magic + TAIL) {
            throw new CorruptFileException("a " + size + "-byte file is too short to be a colfile");
        }
        byte[] head = read(channel, 0, magic);
        if (Arrays.equals(head, ColFileWriter.OLD_MAGIC)) {
            throw new CorruptFileException("colfile version 1 is no longer read; write the file again");
        }
        if (!Arrays.equals(head, ColFileWriter.MAGIC)) {
            throw new CorruptFileException("bad magic at the start of the file");
        }
        ByteBuffer tail = ByteBuffer.wrap(read(channel, size - TAIL, TAIL)).order(ByteOrder.LITTLE_ENDIAN);
        int footerLength = tail.getInt();
        if (!Arrays.equals(Arrays.copyOfRange(tail.array(), 4, TAIL), ColFileWriter.MAGIC)) {
            throw new CorruptFileException("bad magic at the end of the file");
        }
        long footerStart = size - TAIL - footerLength;
        if (footerLength < 4 || footerStart < magic) {
            throw new CorruptFileException("footer length " + footerLength + " does not fit a " + size + "-byte file");
        }
        Footer footer = Footer.parse(read(channel, footerStart, footerLength));
        for (Footer.RowGroup group : footer.groups()) {
            for (ChunkMeta chunk : group.chunks()) {
                if (chunk.offset() < magic || chunk.offset() + chunk.length() > footerStart) {
                    throw new CorruptFileException("chunk at " + chunk.offset() + " lies outside the data region");
                }
            }
        }
        return footer;
    }

    private static byte[] read(FileChannel channel, long position, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new CorruptFileException("file ends before byte " + (position + length));
            }
        }
        return buffer.array();
    }

    public Schema schema() {
        return footer.schema();
    }

    public int rowGroupCount() {
        return footer.groups().size();
    }

    public int rowCount(int group) {
        return footer.groups().get(group).rowCount();
    }

    public ChunkMeta chunk(int group, int column) {
        return footer.groups().get(group).chunks().get(column);
    }

    @Override
    public ChunkStats stats(int group, int column) {
        return chunk(group, column).stats();
    }

    /** Chunk bytes read so far: the projection pushdown measure. */
    public long chunkBytesRead() {
        return chunkBytesRead.get();
    }

    /** One row group, only the named columns. */
    public VectorBatch read(int group, List<String> columns) throws IOException {
        Schema projected = schema().project(columns);
        int rows = rowCount(group);
        ColumnVector[] vectors = new ColumnVector[columns.size()];
        for (int i = 0; i < vectors.length; i++) {
            int column = schema().requireIndexOf(columns.get(i));
            ChunkMeta chunk = chunk(group, column);
            byte[] bytes = read(channel, chunk.offset(), chunk.length());
            chunkBytesRead.addAndGet(bytes.length);
            CRC32C crc = new CRC32C();
            crc.update(bytes);
            if ((int) crc.getValue() != chunk.crc()) {
                throw new CorruptFileException("checksum mismatch in row group " + group + ", column " + columns.get(i));
            }
            byte[] raw = chunk.codec() == Codec.LZ4 ? Lz4.decompress(bytes, chunk.rawLength()) : bytes;
            if (raw.length != chunk.rawLength()) {
                throw new CorruptFileException("row group " + group + ", column " + columns.get(i) + " has "
                        + raw.length + " bytes, not " + chunk.rawLength());
            }
            ByteBuffer in = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            try {
                vectors[i] = Chunks.decode(chunk.encoding(), in, projected.type(i), rows, chunk.stats().nullCount());
            } catch (BufferUnderflowException | IndexOutOfBoundsException | IllegalArgumentException e) {
                throw new CorruptFileException("row group " + group + ", column " + columns.get(i) + " is short");
            }
        }
        return VectorBatch.wrap(projected, vectors, rows);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
