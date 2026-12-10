package columnar.exec.vec;

import columnar.exec.sort.SortKey;
import columnar.types.Schema;
import java.util.List;

/** Compares buffered rows by sort keys. */
final class BufferOrder {

    private final int[] columns;
    private final boolean[] descending;
    private final boolean[] nullsFirst;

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

}
