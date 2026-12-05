package columnar.storage.colfile;

import java.io.IOException;

/** A colfile failed a structural or checksum check. */
public final class CorruptFileException extends IOException {

    public CorruptFileException(String message) {
        super(message);
    }
}
