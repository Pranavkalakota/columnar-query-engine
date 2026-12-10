package columnar.exec.row;

import columnar.exec.sort.SortKey;
import columnar.types.DataType;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.List;

/** Row-at-a-time ORDER BY: buffers every row, then sorts. */
public final class RowSort implements RowOperator {

    private final RowOperator child;
    private final List<SortKey> keys;
    private final DataType[] types;
    private final RowOrder order;
    private final ObjectRow out;
    private final List<Object[]> rows = new ArrayList<>();
    private int cursor;
    private boolean drained;

    public RowSort(RowOperator child, List<SortKey> keys) {
        this.child = child;
        this.keys = List.copyOf(keys);
        Schema schema = child.schema();
        this.types = new DataType[schema.size()];
        for (int i = 0; i < types.length; i++) {
            types[i] = schema.type(i);
        }
        this.order = new RowOrder(schema, this.keys);
        this.out = new ObjectRow(schema);
    }

    @Override
    public Schema schema() {
        return child.schema();
    }

    @Override
    public void open() {
        child.open();
        rows.clear();
        cursor = 0;
        drained = false;
    }

    /** Sorts on the first call, then hands rows out. */
    @Override
    public Row next() {
        if (!drained) {
            drain();
            rows.sort(order::compare);
            drained = true;
        }
        if (cursor >= rows.size()) {
            return null;
        }
        Object[] values = rows.get(cursor++);
        for (int i = 0; i < values.length; i++) {
            out.set(i, values[i]);
        }
        return out;
    }

    /** Copies each row, since the child reuses its cursor. */
    private void drain() {
        Row row;
        while ((row = child.next()) != null) {
            rows.add(RowValues.copy(row, types));
        }
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public String toString() {
        return "RowSort" + keys;
    }
}
