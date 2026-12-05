package columnar.storage.colfile;

import columnar.types.DataType;
import columnar.vector.ColumnVector;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** RLE chunks: run lengths, then one value per run. */
final class Rle {

    private Rle() {
    }

    /** Null when runs are too short to pay. */
    static byte[] encode(ColumnVector v, int rows, int nullCount) {
        int[] starts = new int[Math.max(1, rows / 2)];
        int runs = 0;
        for (int i = 0; i < rows; i++) {
            if (i == 0 || !Rows.equal(v, i - 1, i)) {
                if (runs == starts.length) {
                    return null;
                }
                starts[runs++] = i;
            }
        }
        byte[] values = Plain.encode(Rows.gather(v, starts, runs), runs, 0);
        byte[] bitmap = nullCount > 0 ? Plain.bitmap(v, rows) : new byte[0];
        ByteBuffer out = ByteBuffer.allocate(bitmap.length + 8 + runs * 4 + values.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        out.put(bitmap).putInt(runs);
        for (int r = 0; r < runs; r++) {
            out.putInt((r + 1 < runs ? starts[r + 1] : rows) - starts[r]);
        }
        return out.putInt(values.length).put(values).array();
    }

    static ColumnVector decode(ByteBuffer in, DataType type, int rows, int nullCount) throws CorruptFileException {
        long[] bitmap = Plain.readBitmap(in, rows, nullCount);
        int runs = in.getInt();
        if (runs < 0 || runs > rows || in.remaining() < runs * 4L) {
            throw new CorruptFileException(runs + " runs cannot cover " + rows + " rows");
        }
        int[] index = new int[rows];
        int row = 0;
        for (int r = 0; r < runs; r++) {
            int length = in.getInt();
            if (length < 1 || length > rows - row) {
                throw new CorruptFileException("run " + r + " of length " + length + " overruns " + rows + " rows");
            }
            Arrays.fill(index, row, row + length, r);
            row += length;
        }
        if (row != rows) {
            throw new CorruptFileException("runs cover " + row + " of " + rows + " rows");
        }
        ColumnVector values = Plain.decode(Plain.slice(in, in.getInt()), type, runs, 0);
        if (in.hasRemaining()) {
            throw new CorruptFileException(in.remaining() + " stray bytes after the runs");
        }
        ColumnVector v = Rows.gather(values, index, rows);
        Plain.applyBitmap(v, bitmap, rows);
        return v;
    }
}
