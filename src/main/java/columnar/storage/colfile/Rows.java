package columnar.storage.colfile;

import columnar.types.DataType;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import java.util.Arrays;

/** Row hashing, equality and gathering for the encoders. */
final class Rows {

    private Rows() {
    }

    /** Doubles compare by raw bits, so NaN and -0.0 survive. */
    static boolean equal(ColumnVector v, int a, int b) {
        return switch (v) {
            case IntVector x -> x.get(a) == x.get(b);
            case LongVector x -> x.get(a) == x.get(b);
            case DoubleVector x -> Double.doubleToRawLongBits(x.get(a)) == Double.doubleToRawLongBits(x.get(b));
            case StringVector x -> Arrays.equals(x.data(), x.offsets()[a], x.offsets()[a + 1],
                    x.data(), x.offsets()[b], x.offsets()[b + 1]);
            default -> throw new IllegalArgumentException("no equality for " + v.type());
        };
    }

    static int hash(ColumnVector v, int row) {
        long bits = switch (v) {
            case IntVector x -> x.get(row);
            case LongVector x -> x.get(row);
            case DoubleVector x -> Double.doubleToRawLongBits(x.get(row));
            case StringVector x -> {
                int h = 1;
                for (int i = x.offsets()[row]; i < x.offsets()[row + 1]; i++) {
                    h = 31 * h + x.data()[i];
                }
                yield h;
            }
            default -> throw new IllegalArgumentException("no hash for " + v.type());
        };
        bits *= 0x9E3779B97F4A7C15L;
        return (int) (bits ^ (bits >>> 32));
    }

    /** A new vector whose row i is src's row index[i]. */
    static ColumnVector gather(ColumnVector src, int[] index, int rows) {
        switch (src) {
            case IntVector x -> {
                IntVector out = x.type() == DataType.DATE ? IntVector.dates(rows) : IntVector.ints(rows);
                for (int i = 0; i < rows; i++) {
                    out.values()[i] = x.get(index[i]);
                }
                return out;
            }
            case LongVector x -> {
                LongVector out = new LongVector(rows);
                for (int i = 0; i < rows; i++) {
                    out.values()[i] = x.get(index[i]);
                }
                return out;
            }
            case DoubleVector x -> {
                DoubleVector out = new DoubleVector(rows);
                for (int i = 0; i < rows; i++) {
                    out.values()[i] = x.get(index[i]);
                }
                return out;
            }
            case StringVector x -> {
                int[] offsets = new int[rows + 1];
                for (int i = 0; i < rows; i++) {
                    offsets[i + 1] = offsets[i] + x.offsets()[index[i] + 1] - x.offsets()[index[i]];
                }
                byte[] pool = new byte[offsets[rows]];
                for (int i = 0; i < rows; i++) {
                    System.arraycopy(x.data(), x.offsets()[index[i]], pool, offsets[i], offsets[i + 1] - offsets[i]);
                }
                StringVector out = new StringVector(rows, 1);
                out.adopt(pool, offsets, rows);
                return out;
            }
            default -> throw new IllegalArgumentException("cannot gather " + src.type());
        }
    }
}
