package columnar.storage.colfile;

/** Where a chunk sits; length is stored bytes, rawLength decoded. */
public record ChunkMeta(long offset, int length, Encoding encoding, Codec codec, int rawLength, ChunkStats stats,
        int crc) {
}
