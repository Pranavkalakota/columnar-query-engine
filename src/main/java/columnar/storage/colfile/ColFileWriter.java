package columnar.storage.colfile;

import columnar.storage.InMemoryTable;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;

/** Writes a table as row groups of column chunks. */
public final class ColFileWriter {

    public static final int DEFAULT_ROW_GROUP = 131_072;
    /** Version 2 added each chunk's codec and raw length. */
    static final byte[] MAGIC = "CQF2".getBytes(StandardCharsets.US_ASCII);
    static final byte[] OLD_MAGIC = "CQF1".getBytes(StandardCharsets.US_ASCII);
    public static final Codec DEFAULT_CODEC = Codec.NONE;

    private final OutputStream out;
    private final Schema schema;
    private final int groupRows;
    /** Null picks the smallest encoding per chunk. */
    private final Encoding only;
    private final Codec codec;
    private final VectorBatch staging;
    private final List<Footer.RowGroup> groups = new ArrayList<>();
    private int filled;
    private long position;

    private ColFileWriter(OutputStream out, Schema schema, int groupRows, Encoding only, Codec codec) {
        this.out = out;
        this.only = only;
        this.codec = codec;
        this.schema = schema;
        this.groupRows = groupRows;
        this.staging = VectorBatch.allocate(schema, groupRows);
    }

    public static void write(Path file, InMemoryTable table) throws IOException {
        write(file, table.schema(), table.batches(), DEFAULT_ROW_GROUP);
    }

    public static void write(Path file, Schema schema, Iterable<VectorBatch> batches, int groupRows)
            throws IOException {
        write(file, schema, batches, groupRows, null);
    }

    /** Uses one encoding wherever it applies, PLAIN elsewhere. */
    public static void write(Path file, Schema schema, Iterable<VectorBatch> batches, int groupRows,
            Encoding only) throws IOException {
        write(file, schema, batches, groupRows, only, DEFAULT_CODEC);
    }

    /** LZ4 is kept per chunk only where it saves bytes. */
    public static void write(Path file, Schema schema, Iterable<VectorBatch> batches, int groupRows,
            Encoding only, Codec codec) throws IOException {
        if (groupRows < 1) {
            throw new IllegalArgumentException("row groups need at least one row: " + groupRows);
        }
        try (OutputStream stream = new BufferedOutputStream(Files.newOutputStream(file), 1 << 16)) {
            ColFileWriter writer = new ColFileWriter(stream, schema, groupRows, only, codec);
            writer.emit(MAGIC);
            for (VectorBatch batch : batches) {
                writer.append(batch);
            }
            writer.finish();
        }
    }

    private void emit(byte[] bytes) throws IOException {
        out.write(bytes);
        position += bytes.length;
    }

    private void append(VectorBatch batch) throws IOException {
        int done = 0;
        int rows = batch.selectedCount();
        while (done < rows) {
            int n = Math.min(rows - done, groupRows - filled);
            for (int c = 0; c < schema.size(); c++) {
                copy(batch, c, done, n, staging.column(c), filled);
            }
            filled += n;
            done += n;
            if (filled == groupRows) {
                flush();
            }
        }
    }

    /** Copies n selected rows into dst, starting at a row. */
    private static void copy(VectorBatch from, int column, int start, int n, ColumnVector dst, int at) {
        ColumnVector src = from.column(column);
        for (int i = 0; i < n; i++) {
            int r = from.rowIndex(start + i);
            boolean isNull = src.isNull(r);
            switch (dst) {
                case IntVector d -> d.set(at + i, isNull ? 0 : ((IntVector) src).get(r));
                case LongVector d -> d.set(at + i, isNull ? 0 : ((LongVector) src).get(r));
                case DoubleVector d -> d.set(at + i, isNull ? 0 : ((DoubleVector) src).get(r));
                case BooleanVector d -> d.set(at + i, !isNull && ((BooleanVector) src).get(r));
                case StringVector d -> {
                    StringVector s = (StringVector) src;
                    d.append(s.data(), s.offsets()[r], isNull ? 0 : s.byteLength(r));
                }
                default -> throw new IllegalArgumentException("cannot write " + dst.type());
            }
            if (isNull) {
                dst.setNull(at + i);
            }
        }
    }

    private void flush() throws IOException {
        List<ChunkMeta> chunks = new ArrayList<>(schema.size());
        for (int c = 0; c < schema.size(); c++) {
            ColumnVector column = staging.column(c);
            ChunkStats stats = ChunkStats.of(column, filled);
            Map.Entry<Encoding, byte[]> encoded = only == null ? Chunks.smallest(column, filled, stats.nullCount())
                    : forced(column, stats.nullCount());
            byte[] raw = encoded.getValue();
            byte[] packed = codec == Codec.LZ4 ? Lz4.compress(raw) : null;
            byte[] bytes = packed == null ? raw : packed;
            CRC32C crc = new CRC32C();
            crc.update(bytes);
            chunks.add(new ChunkMeta(position, bytes.length, encoded.getKey(), packed == null ? Codec.NONE : Codec.LZ4,
                    raw.length, stats, (int) crc.getValue()));
            emit(bytes);
        }
        groups.add(new Footer.RowGroup(filled, chunks));
        staging.reset(groupRows);
        filled = 0;
    }

    private Map.Entry<Encoding, byte[]> forced(ColumnVector column, int nullCount) {
        Map<Encoding, byte[]> all = Chunks.candidates(column, filled, nullCount);
        Encoding use = all.containsKey(only) ? only : Encoding.PLAIN;
        return Map.entry(use, all.get(use));
    }

    private void finish() throws IOException {
        if (filled > 0) {
            flush();
        }
        byte[] footer = new Footer(schema, groups).toBytes();
        emit(footer);
        emit(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(footer.length).array());
        emit(MAGIC);
    }
}
