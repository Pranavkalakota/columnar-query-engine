package columnar.storage.parquet;

import columnar.storage.RowGroupFile;
import columnar.storage.colfile.ChunkStats;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Reads flat Parquet files, one row group at a time. */
public final class ParquetReader implements RowGroupFile {

    private final FileChannel channel;
    private final ParquetMetadata.File meta;
    private final List<ParquetSchema.Leaf> leaves;
    private final Schema schema;
    private final AtomicLong chunkBytesRead = new AtomicLong();

    private ParquetReader(FileChannel channel) throws IOException {
        this.channel = channel;
        this.meta = ParquetFooter.read(channel);
        this.leaves = ParquetSchema.leaves(meta.schema());
        this.schema = ParquetSchema.schema(leaves);
        long size = channel.size();
        for (ParquetMetadata.RowGroup g : meta.rowGroups()) {
            if (g.columns().size() != leaves.size() || g.numRows() > Integer.MAX_VALUE || g.numRows() < 0) {
                throw new ParquetException("a row group does not match the schema's " + leaves.size() + " columns");
            }
            for (int c = 0; c < leaves.size(); c++) {
                ParquetMetadata.Column col = g.columns().get(c);
                if (col.type() != leaves.get(c).physical() || !col.path().equals(List.of(leaves.get(c).name()))) {
                    throw new ParquetException("chunk " + col.path() + " does not match column " + leaves.get(c).name());
                }
                if (col.start() < 4 || col.compressedSize() > Integer.MAX_VALUE
                        || col.start() + col.compressedSize() > size) {
                    throw new ParquetException("chunk " + col.path() + " lies outside the file");
                }
            }
        }
    }

    public static ParquetReader open(Path file) throws IOException {
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            return new ParquetReader(channel);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public int rowGroupCount() {
        return meta.rowGroups().size();
    }

    @Override
    public int rowCount(int group) {
        return (int) meta.rowGroups().get(group).numRows();
    }

    public String createdBy() {
        return meta.createdBy();
    }

    @Override
    public long chunkBytesRead() {
        return chunkBytesRead.get();
    }

    @Override
    public VectorBatch read(int group, List<String> columns) throws IOException {
        Schema projected = schema.project(columns);
        int rows = rowCount(group);
        ColumnVector[] vectors = new ColumnVector[columns.size()];
        for (int i = 0; i < vectors.length; i++) {
            int c = schema.requireIndexOf(columns.get(i));
            ParquetMetadata.Column col = meta.rowGroups().get(group).columns().get(c);
            byte[] bytes = ParquetFooter.read(channel, col.start(), (int) col.compressedSize());
            chunkBytesRead.addAndGet(bytes.length);
            vectors[i] = ColumnChunkDecoder.decode(leaves.get(c), col.codec(), bytes, rows);
        }
        return VectorBatch.wrap(projected, vectors, rows);
    }

    @Override
    public ChunkStats stats(int group, int column) {
        return ParquetStats.of(meta.rowGroups().get(group).columns().get(column).statistics(),
                leaves.get(column).physical(), rowCount(group));
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
