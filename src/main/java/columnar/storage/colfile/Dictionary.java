package columnar.storage.colfile;

import columnar.types.DataType;
import columnar.vector.ColumnVector;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** DICTIONARY chunks: distinct values once, then a code per row. */
final class Dictionary {

    static final int MAX_DISTINCT = 1 << 16;

    private Dictionary() {
    }

    /** Null when too many distinct values to pay. */
    static byte[] encode(ColumnVector v, int rows, int nullCount) {
        int limit = Math.min(MAX_DISTINCT, Math.max(1, rows / 2));
        int mask = Integer.highestOneBit(Math.max(2, Math.min(limit, rows)) * 2) * 2 - 1;
        int[] table = new int[mask + 1];
        int[] firsts = new int[Math.min(limit, rows)];
        int[] codes = new int[rows];
        int distinct = 0;
        for (int i = 0; i < rows; i++) {
            int slot = Rows.hash(v, i) & mask;
            while (table[slot] != 0 && !Rows.equal(v, firsts[table[slot] - 1], i)) {
                slot = (slot + 1) & mask;
            }
            if (table[slot] == 0) {
                if (distinct == firsts.length) {
                    return null;
                }
                firsts[distinct] = i;
                table[slot] = ++distinct;
            }
            codes[i] = table[slot] - 1;
        }
        byte[] values = Plain.encode(Rows.gather(v, firsts, distinct), distinct, 0);
        int width = distinct <= 256 ? 1 : 2;
        byte[] bitmap = nullCount > 0 ? Plain.bitmap(v, rows) : new byte[0];
        ByteBuffer out = ByteBuffer.allocate(bitmap.length + 12 + values.length + rows * width)
                .order(ByteOrder.LITTLE_ENDIAN);
        out.put(bitmap).putInt(distinct).putInt(values.length).put(values).putInt(width);
        for (int i = 0; i < rows; i++) {
            if (width == 1) {
                out.put((byte) codes[i]);
            } else {
                out.putShort((short) codes[i]);
            }
        }
        return out.array();
    }

    static ColumnVector decode(ByteBuffer in, DataType type, int rows, int nullCount) throws CorruptFileException {
        long[] bitmap = Plain.readBitmap(in, rows, nullCount);
        int distinct = in.getInt();
        if (distinct < 1 || distinct > Math.min(rows, MAX_DISTINCT)) {
            throw new CorruptFileException("a " + distinct + "-entry dictionary for " + rows + " rows");
        }
        int length = in.getInt();
        ColumnVector values = Plain.decode(Plain.slice(in, length), type, distinct, 0);
        int width = in.getInt();
        if ((width != 1 && width != 2) || in.remaining() != rows * width) {
            throw new CorruptFileException("dictionary codes do not fit " + rows + " rows");
        }
        int[] codes = new int[rows];
        for (int i = 0; i < rows; i++) {
            codes[i] = width == 1 ? in.get() & 0xFF : in.getShort() & 0xFFFF;
            if (codes[i] >= distinct) {
                throw new CorruptFileException("code " + codes[i] + " past a " + distinct + "-entry dictionary");
            }
        }
        ColumnVector v = Rows.gather(values, codes, rows);
        Plain.applyBitmap(v, bitmap, rows);
        return v;
    }
}
