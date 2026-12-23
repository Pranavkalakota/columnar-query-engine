package columnar.storage.colfile;

import columnar.types.DataType;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** PLAIN chunks: optional null bitmap, then values as stored. */
final class Plain {

    private Plain() {
    }

    static int words(int rows) {
        return (rows + 63) >>> 6;
    }

    static byte[] encode(ColumnVector v, int rows, int nullCount) {
        int bitmap = nullCount > 0 ? words(rows) * 8 : 0;
        int body = switch (v) {
            case IntVector x -> rows * 4;
            case LongVector x -> rows * 8;
            case DoubleVector x -> rows * 8;
            case BooleanVector x -> words(rows) * 8;
            case StringVector x -> (rows + 1) * 4 + x.offsets()[rows];
            default -> throw new IllegalArgumentException("cannot encode " + v.type());
        };
        ByteBuffer out = ByteBuffer.allocate(bitmap + body).order(ByteOrder.LITTLE_ENDIAN);
        if (bitmap > 0) {
            out.put(bitmap(v, rows));
        }
        switch (v) {
            case IntVector x -> out.asIntBuffer().put(x.values(), 0, rows);
            case LongVector x -> out.asLongBuffer().put(x.values(), 0, rows);
            case DoubleVector x -> out.asDoubleBuffer().put(x.values(), 0, rows);
            case BooleanVector x -> out.asLongBuffer().put(x.words(), 0, words(rows));
            case StringVector x -> {
                out.asIntBuffer().put(x.offsets(), 0, rows + 1);
                out.position(bitmap + (rows + 1) * 4);
                out.put(x.data(), 0, x.offsets()[rows]);
            }
            default -> throw new IllegalArgumentException("cannot encode " + v.type());
        }
        if (nullCount > 0 && !(v instanceof StringVector)) {
            zeroNullSlots(v, out, bitmap, rows);
        }
        return out.array();
    }

    /** Null slots hold zero, so files never carry stale bytes. */
    private static void zeroNullSlots(ColumnVector v, ByteBuffer out, int bitmap, int rows) {
        for (int i = 0; i < rows; i++) {
            if (v.isNull(i)) {
                switch (v) {
                    case IntVector x -> out.putInt(bitmap + i * 4, 0);
                    case BooleanVector x -> {
                        int at = bitmap + (i >>> 6) * 8;
                        out.putLong(at, out.getLong(at) & ~(1L << (i & 63)));
                    }
                    default -> out.putLong(bitmap + i * 8, 0);
                }
            }
        }
    }

    static ColumnVector decode(ByteBuffer in, DataType type, int rows, int nullCount) throws CorruptFileException {
        int bitmapBytes = nullCount > 0 ? words(rows) * 8 : 0;
        long fixed = switch (type) {
            case INT32, DATE -> rows * 4L;
            case INT64, DECIMAL, DOUBLE -> rows * 8L;
            case BOOLEAN -> words(rows) * 8L;
            case VARCHAR -> (rows + 1) * 4L;
        };
        boolean exact = type != DataType.VARCHAR;
        if (exact ? in.remaining() != bitmapBytes + fixed : in.remaining() < bitmapBytes + fixed) {
            throw new CorruptFileException(in.remaining() + " bytes cannot hold " + rows + " " + type + " rows");
        }
        long[] bitmap = readBitmap(in, rows, nullCount);
        ColumnVector v = switch (type) {
            case INT32, DATE -> {
                IntVector x = type == DataType.DATE ? IntVector.dates(rows) : IntVector.ints(rows);
                in.asIntBuffer().get(x.values(), 0, rows);
                yield x;
            }
            case INT64, DECIMAL -> {
                LongVector x = new LongVector(rows);
                in.asLongBuffer().get(x.values(), 0, rows);
                yield x;
            }
            case DOUBLE -> {
                DoubleVector x = new DoubleVector(rows);
                in.asDoubleBuffer().get(x.values(), 0, rows);
                yield x;
            }
            case BOOLEAN -> {
                BooleanVector x = new BooleanVector(rows);
                in.asLongBuffer().get(x.words(), 0, words(rows));
                yield x;
            }
            case VARCHAR -> strings(in, rows);
        };
        applyBitmap(v, bitmap, rows);
        return v;
    }

    /** The validity words a chunk with NULLs starts with. */
    static byte[] bitmap(ColumnVector v, int rows) {
        ByteBuffer out = ByteBuffer.allocate(words(rows) * 8).order(ByteOrder.LITTLE_ENDIAN);
        out.asLongBuffer().put(v.validity().words(), 0, words(rows));
        return out.array();
    }

    /** Reads the bitmap when there are NULLs, else returns null. */
    static long[] readBitmap(ByteBuffer in, int rows, int nullCount) {
        if (nullCount == 0) {
            return null;
        }
        long[] bitmap = new long[words(rows)];
        in.asLongBuffer().get(bitmap);
        in.position(in.position() + bitmap.length * 8);
        return bitmap;
    }

    static void applyBitmap(ColumnVector v, long[] bitmap, int rows) {
        if (bitmap == null) {
            return;
        }
        for (int i = 0; i < rows; i++) {
            if ((bitmap[i >>> 6] & (1L << (i & 63))) == 0) {
                v.setNull(i);
            }
        }
    }

    private static StringVector strings(ByteBuffer in, int rows) throws CorruptFileException {
        int[] offsets = new int[rows + 1];
        in.asIntBuffer().get(offsets);
        in.position(in.position() + offsets.length * 4);
        for (int i = 0; i < rows; i++) {
            if (offsets[i] > offsets[i + 1]) {
                throw new CorruptFileException("string offsets go backwards at row " + i);
            }
        }
        if (offsets[0] != 0 || offsets[rows] != in.remaining()) {
            throw new CorruptFileException("string offsets do not cover the chunk");
        }
        byte[] pool = new byte[offsets[rows]];
        in.get(pool);
        StringVector x = new StringVector(rows, 1);
        x.adopt(pool, offsets, rows);
        return x;
    }

    /** The next length bytes as their own buffer. */
    static ByteBuffer slice(ByteBuffer in, int length) throws CorruptFileException {
        if (length < 0 || length > in.remaining()) {
            throw new CorruptFileException("a " + length + "-byte section runs past its chunk");
        }
        ByteBuffer out = in.slice(in.position(), length).order(ByteOrder.LITTLE_ENDIAN);
        in.position(in.position() + length);
        return out;
    }
}
