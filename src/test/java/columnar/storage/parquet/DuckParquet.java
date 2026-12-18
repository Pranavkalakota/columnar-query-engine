package columnar.storage.parquet;

import columnar.differential.DuckDbOracle;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Writes Parquet files with DuckDB, for tests to read back. */
final class DuckParquet implements AutoCloseable {

    final DuckDbOracle duck = DuckDbOracle.inMemory();
    private final Path dir;

    DuckParquet(Path dir) {
        this.dir = dir;
    }

    /** COPY the query to name.parquet, with extra COPY options. */
    Path write(String name, String select, String options) {
        Path file = dir.resolve(name + ".parquet");
        duck.execute("COPY (" + select + ") TO '" + DuckDbOracle.quote(file) + "' (FORMAT PARQUET" + options + ")");
        return file;
    }

    static ParquetMetadata.File footer(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return ParquetFooter.read(channel);
        }
    }

    @Override
    public void close() {
        duck.close();
    }
}
