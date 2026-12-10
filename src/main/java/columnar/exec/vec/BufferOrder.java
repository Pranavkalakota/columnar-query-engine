package columnar.exec.vec;

import columnar.exec.sort.SortKey;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.VectorBatch;
import java.util.Arrays;
import java.util.List;

/** Compares buffered rows by sort keys. */
final class BufferOrder {

    private final int[] columns;
    private final boolean[] descending;
    private final boolean[] nullsFirst;
    private int[] signs = new int[0];
    private int[] scratch = new int[0];

    BufferOrder(Schema schema, List<SortKey> keys) {
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("a sort needs at least one key");
        }
        this.columns = new int[keys.size()];
        this.descending = new boolean[keys.size()];
        this.nullsFirst = new boolean[keys.size()];
        for (int k = 0; k < columns.length; k++) {
            columns[k] = schema.requireIndexOf(keys.get(k).column());
            descending[k] = keys.get(k).descending();
            nullsFirst[k] = keys.get(k).nullsFirst();
        }
    }

    /** NULLs go where each key says, either direction. */
    int compare(ColumnBuffer[] buffers, int i, int j) {
        for (int k = 0; k < columns.length; k++) {
            ColumnBuffer buffer = buffers[columns[k]];
            boolean iNull = buffer.isNull(i);
            boolean jNull = buffer.isNull(j);
            if (iNull || jNull) {
                if (iNull && jNull) {
                    continue;
                }
                return iNull == nullsFirst[k] ? -1 : 1;
            }
            int c = buffer.compare(i, j);
            if (c != 0) {
                return descending[k] ? -c : c;
            }
        }
        return 0;
    }

    /** Writes batch rows sorting before entry j; returns how many. */
    int selectBefore(ColumnBuffer[] buffers, int j, VectorBatch batch, int[] out) {
        int n = batch.selectedCount();
        if (signs.length < n) {
            signs = new int[n];
            scratch = new int[n];
        }
        if (batch.hasSelection()) {
            System.arraycopy(batch.selection(), 0, out, 0, n);
        } else {
            for (int i = 0; i < n; i++) {
                out[i] = i;
            }
        }
        Arrays.fill(signs, 0, n, 0);
        for (int k = 0; k < columns.length; k++) {
            compareKey(k, buffers[columns[k]], j, batch.column(columns[k]), out, n);
            int worst = k == columns.length - 1 ? -1 : 0;
            int kept = 0;
            for (int i = 0; i < n; i++) {
                int sign = signs[i] != 0 ? signs[i] : scratch[i];
                if (sign <= worst) {
                    out[kept] = out[i];
                    signs[kept++] = sign;
                }
            }
            n = kept;
        }
        return n;
    }

    /** One key of many rows against entry j, into scratch. */
    private void compareKey(int k, ColumnBuffer buffer, int j, ColumnVector v, int[] rows, int n) {
        boolean jNull = buffer.isNull(j);
        if (!jNull) {
            buffer.compareEach(v, rows, n, j, scratch);
            if (descending[k]) {
                for (int i = 0; i < n; i++) {
                    scratch[i] = -scratch[i];
                }
            }
        }
        if (jNull || v.mayHaveNulls()) {
            for (int i = 0; i < n; i++) {
                boolean iNull = v.isNull(rows[i]);
                if (iNull && jNull) {
                    scratch[i] = 0;
                } else if (iNull || jNull) {
                    scratch[i] = iNull == nullsFirst[k] ? -1 : 1;
                }
            }
        }
    }
}
