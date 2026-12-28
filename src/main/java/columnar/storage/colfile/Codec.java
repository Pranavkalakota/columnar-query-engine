package columnar.storage.colfile;

/** How a chunk's encoded bytes are compressed on disk. */
public enum Codec {
    NONE,
    LZ4
}
