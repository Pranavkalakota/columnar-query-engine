package columnar.storage;

import columnar.storage.colfile.ChunkStats;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.util.List;

/** Colfile or Parquet, read one row group at a time. */
public interface RowGroupFile extends AutoCloseable {

    Schema schema();

    int rowGroupCount();

    int rowCount(int group);

    /** One chunk's zone map, or null when unknown. */
    ChunkStats stats(int group, int column);

    /** One row group, only the named columns. */
    VectorBatch read(int group, List<String> columns) throws IOException;

    /** Column chunk bytes read so far. */
    long chunkBytesRead();

    @Override
    void close() throws IOException;
}
