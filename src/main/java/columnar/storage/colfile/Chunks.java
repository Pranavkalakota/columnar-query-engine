package columnar.storage.colfile;

import columnar.types.DataType;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.Map;

/** Tries every encoding for a chunk and keeps the smallest. */
final class Chunks {

    private Chunks() {
    }

    /** Each encoding that applies, with its bytes. */
    static Map<Encoding, byte[]> candidates(ColumnVector v, int rows, int nullCount) {
        Map<Encoding, byte[]> out = new EnumMap<>(Encoding.class);
        out.put(Encoding.PLAIN, Plain.encode(v, rows, nullCount));
        if (!(v instanceof BooleanVector) && rows > 0) {
            byte[] dictionary = Dictionary.encode(v, rows, nullCount);
            if (dictionary != null) {
                out.put(Encoding.DICTIONARY, dictionary);
            }
            byte[] rle = Rle.encode(v, rows, nullCount);
            if (rle != null) {
                out.put(Encoding.RLE, rle);
            }
        }
        return out;
    }

    /** The smallest candidate; PLAIN wins ties. */
    static Map.Entry<Encoding, byte[]> smallest(ColumnVector v, int rows, int nullCount) {
        Map.Entry<Encoding, byte[]> best = null;
        for (Map.Entry<Encoding, byte[]> entry : candidates(v, rows, nullCount).entrySet()) {
            if (best == null || entry.getValue().length < best.getValue().length) {
                best = entry;
            }
        }
        return best;
    }

    static ColumnVector decode(Encoding encoding, ByteBuffer in, DataType type, int rows, int nullCount)
            throws CorruptFileException {
        return switch (encoding) {
            case PLAIN -> Plain.decode(in, type, rows, nullCount);
            case DICTIONARY -> Dictionary.decode(in, type, rows, nullCount);
            case RLE -> Rle.decode(in, type, rows, nullCount);
        };
    }
}
