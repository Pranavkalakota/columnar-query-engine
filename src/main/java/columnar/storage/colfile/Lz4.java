package columnar.storage.colfile;

import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

/** LZ4 blocks through lz4-java's pure Java, bounds-checked code. */
final class Lz4 {

    /** LZ4 cannot expand a byte into more than 255. */
    private static final int MAX_RATIO = 255;
    private static final LZ4Compressor COMPRESSOR = LZ4Factory.safeInstance().fastCompressor();
    private static final LZ4SafeDecompressor DECOMPRESSOR = LZ4Factory.safeInstance().safeDecompressor();

    private Lz4() {
    }

    /** Null when compressing would not save a byte. */
    static byte[] compress(byte[] raw) {
        byte[] out = new byte[COMPRESSOR.maxCompressedLength(raw.length)];
        int n = COMPRESSOR.compress(raw, 0, raw.length, out, 0, out.length);
        return n < raw.length ? java.util.Arrays.copyOf(out, n) : null;
    }

    static byte[] decompress(byte[] stored, int rawLength) throws CorruptFileException {
        if (rawLength < 0 || (long) stored.length * MAX_RATIO < rawLength) {
            throw new CorruptFileException(stored.length + " LZ4 bytes cannot hold " + rawLength);
        }
        byte[] raw = new byte[rawLength];
        int n;
        try {
            n = DECOMPRESSOR.decompress(stored, 0, stored.length, raw, 0, rawLength);
        } catch (LZ4Exception e) {
            throw new CorruptFileException("LZ4 block is malformed: " + e.getMessage());
        }
        if (n != rawLength) {
            throw new CorruptFileException("LZ4 block held " + n + " bytes, not " + rawLength);
        }
        return raw;
    }
}
