package columnar.storage.colfile;

/** Where a column chunk sits, and what it holds. */
public record ChunkMeta(long offset, int length, Encoding encoding, ChunkStats stats, int crc) {
}
