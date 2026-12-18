package columnar.storage.parquet;

import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import java.nio.ByteBuffer;

/** PLAIN values and dictionary lookups, written to chosen rows. */
final class Plain {

    private Plain() {
    }

    /** Reads count values; value i goes to row rows[i] of out. */
    static void read(ByteBuffer in, int physical, ColumnVector out, int[] rows, int count) throws ParquetException {
        switch (out) {
            case IntVector v -> {
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], in.getInt());
                }
            }
            case LongVector v -> {
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], in.getLong());
                }
            }
            case DoubleVector v -> {
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], physical == ParquetSchema.FLOAT ? in.getFloat() : in.getDouble());
                }
            }
            case BooleanVector v -> {
                int start = in.position();
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], (in.get(start + i / 8) >>> (i % 8) & 1) != 0);
                }
                in.position(start + (count + 7) / 8);
            }
            case StringVector v -> {
                byte[] array = in.array();
                for (int i = 0; i < count; i++) {
                    int length = in.getInt();
                    if (length < 0 || length > in.remaining()) {
                        throw new ParquetException("a string of " + length + " bytes overruns its page");
                    }
                    padNulls(v, rows[i]);
                    v.append(array, in.arrayOffset() + in.position(), length);
                    in.position(in.position() + length);
                }
            }
            default -> throw new IllegalArgumentException("no PLAIN reader for " + out.type());
        }
    }

    /** Copies dictionary entry ids[i] to row rows[i]. */
    static void lookup(ColumnVector dict, int[] ids, ColumnVector out, int[] rows, int count) throws ParquetException {
        int size = dict instanceof StringVector s ? s.rowCount() : dict.capacity();
        for (int i = 0; i < count; i++) {
            if (ids[i] < 0 || ids[i] >= size) {
                throw new ParquetException("dictionary index " + ids[i] + " is outside a " + size + "-entry dictionary");
            }
        }
        switch (out) {
            case IntVector v -> {
                int[] d = ((IntVector) dict).values();
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], d[ids[i]]);
                }
            }
            case LongVector v -> {
                long[] d = ((LongVector) dict).values();
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], d[ids[i]]);
                }
            }
            case DoubleVector v -> {
                double[] d = ((DoubleVector) dict).values();
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], d[ids[i]]);
                }
            }
            case BooleanVector v -> {
                for (int i = 0; i < count; i++) {
                    v.set(rows[i], ((BooleanVector) dict).get(ids[i]));
                }
            }
            case StringVector v -> {
                StringVector d = (StringVector) dict;
                for (int i = 0; i < count; i++) {
                    padNulls(v, rows[i]);
                    int from = d.offsets()[ids[i]];
                    v.append(d.data(), from, d.offsets()[ids[i] + 1] - from);
                }
            }
            default -> throw new IllegalArgumentException("no dictionary reader for " + out.type());
        }
    }

    /** Strings append in order, so NULLs fill the gaps up to row. */
    static void padNulls(StringVector v, int row) {
        while (v.rowCount() < row) {
            v.appendNull();
        }
    }
}
