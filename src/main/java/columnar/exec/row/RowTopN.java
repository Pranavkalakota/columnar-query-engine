package columnar.exec.row;

import columnar.exec.sort.SortKey;
import columnar.types.DataType;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

/** ORDER BY with LIMIT: keeps only the best n rows. */
public final class RowTopN implements RowOperator {

    /** Arrival breaks ties, matching a stable sort. */
    private record Entry(Object[] values, long arrival) {
    }

    private final RowOperator child;
    private final List<SortKey> keys;
    private final long limit;
    private final DataType[] types;
    private final RowOrder order;
    private final Comparator<Entry> best;
    private final ObjectRow out;
    private List<Entry> sorted;
    private int cursor;

    public RowTopN(RowOperator child, List<SortKey> keys, long limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("a limit cannot be negative: " + limit);
        }
        this.child = child;
        this.keys = List.copyOf(keys);
        this.limit = limit;
        Schema schema = child.schema();
        this.types = new DataType[schema.size()];
        for (int i = 0; i < types.length; i++) {
            types[i] = schema.type(i);
        }
        this.order = new RowOrder(schema, this.keys);
        this.best = (a, b) -> {
            int c = order.compare(a.values(), b.values());
            return c != 0 ? c : Long.compare(a.arrival(), b.arrival());
        };
        this.out = new ObjectRow(schema);
    }

    @Override
    public Schema schema() {
        return child.schema();
    }

    @Override
    public void open() {
        child.open();
        sorted = null;
        cursor = 0;
    }

    /** Reads everything on the first call, unless n is zero. */
    @Override
    public Row next() {
        if (sorted == null) {
            sorted = limit == 0 ? List.of() : drain();
        }
        if (cursor >= sorted.size()) {
            return null;
        }
        Object[] values = sorted.get(cursor++).values();
        for (int i = 0; i < values.length; i++) {
            out.set(i, values[i]);
        }
        return out;
    }

    /** Copies a row only once it beats the worst kept. */
    private List<Entry> drain() {
        PriorityQueue<Entry> worstFirst = new PriorityQueue<>(best.reversed());
        long arrival = 0;
        Row row;
        while ((row = child.next()) != null) {
            if (worstFirst.size() == limit) {
                if (order.compare(row, worstFirst.peek().values()) >= 0) {
                    continue;
                }
                worstFirst.poll();
            }
            worstFirst.add(new Entry(RowValues.copy(row, types), arrival++));
        }
        List<Entry> kept = new ArrayList<>(worstFirst);
        kept.sort(best);
        return kept;
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public String toString() {
        return "RowTopN(" + limit + ")" + keys;
    }
}
