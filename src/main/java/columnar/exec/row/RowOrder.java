package columnar.exec.row;

import columnar.exec.sort.SortKey;
import columnar.types.DataType;
import columnar.types.Ordering;
import columnar.types.Schema;
import java.util.List;

/** Compares copied rows by sort keys. */
final class RowOrder {

    private final int[] columns;
    private final DataType[] types;
    private final boolean[] descending;
    private final boolean[] nullsFirst;

    RowOrder(Schema schema, List<SortKey> keys) {
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("a sort needs at least one key");
        }
        this.columns = new int[keys.size()];
        this.types = new DataType[keys.size()];
        this.descending = new boolean[keys.size()];
        this.nullsFirst = new boolean[keys.size()];
        for (int k = 0; k < columns.length; k++) {
            columns[k] = schema.requireIndexOf(keys.get(k).column());
            types[k] = schema.type(columns[k]);
            descending[k] = keys.get(k).descending();
            nullsFirst[k] = keys.get(k).nullsFirst();
        }
    }

    int compare(Object[] a, Object[] b) {
        for (int k = 0; k < columns.length; k++) {
            Object x = a[columns[k]];
            Object y = b[columns[k]];
            if (x == null || y == null) {
                if (x == null && y == null) {
                    continue;
                }
                return (x == null) == nullsFirst[k] ? -1 : 1;
            }
            int c = compareValues(types[k], x, y);
            if (c != 0) {
                return descending[k] ? -c : c;
            }
        }
        return 0;
    }

    private static int compareValues(DataType type, Object x, Object y) {
        return switch (type) {
            case INT32, DATE -> Integer.compare((Integer) x, (Integer) y);
            case INT64 -> Long.compare((Long) x, (Long) y);
            case DOUBLE -> Ordering.compareDoubles((Double) x, (Double) y);
            case BOOLEAN -> Boolean.compare((Boolean) x, (Boolean) y);
            case VARCHAR -> Ordering.compareStrings((String) x, (String) y);
        };
    }
}
