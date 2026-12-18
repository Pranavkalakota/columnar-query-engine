package columnar.storage.parquet;

import java.io.IOException;

/** A Parquet file is corrupt or uses something unsupported. */
public final class ParquetException extends IOException {

    public ParquetException(String message) {
        super(message);
    }

    public static ParquetException unsupported(String what) {
        return new ParquetException("unsupported: " + what);
    }
}
