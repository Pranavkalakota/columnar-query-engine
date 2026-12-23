package columnar.exec.vec;

import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.VectorBatch;
import java.util.Arrays;
import java.util.List;

/** A join's build side; read-only and shareable once built. */
public final class JoinTable {

    private final Schema schema;
    private final List<String> keyNames;
    private final int[] keyColumns;
    private final boolean padded;
    private GroupKeys keys;
    private ColumnBuffer[] columns;
    private int[] head = new int[0];
    private int[] tail = new int[0];
    private int[] next = new int[0];
    private int[] keep = new int[0];
    private int rows;

    public JoinTable(Schema schema, List<String> keyNames) {
        this(schema, keyNames, false);
    }

    /** Padded tables end with an all-NULL row for left joins. */
    public JoinTable(Schema schema, List<String> keyNames, boolean padded) {
        this.padded = padded;
        this.schema = schema;
        this.keyNames = List.copyOf(keyNames);
        this.keyColumns = keyNames.stream().mapToInt(schema::requireIndexOf).toArray();
        this.keys = new GroupKeys(schema, this.keyNames);
    }

    public Schema schema() {
        return schema;
    }

    int[] keyColumns() {
        return keyColumns;
    }

    /** Drains the input, chaining each key's rows in arrival order. */
    public void build(VectorOperator input) {
        keys = new GroupKeys(schema, keyNames);
        columns = ColumnBuffer.forSchema(schema);
        Arrays.fill(head, -1);
        rows = 0;
        VectorBatch batch;
        while ((batch = input.next()) != null) {
            if (keep.length < batch.selectedCount()) {
                keep = new int[batch.selectedCount()];
            }
            int n = nonNullKeys(batch, keyColumns, keep);
            for (int c = 0; c < columns.length; c++) {
                columns[c].appendAll(batch.column(c), keep, n);
            }
            for (int i = 0; i < n; i++) {
                link(keys.ordinalOf(batch, keep[i]));
            }
        }
        if (padded) {
            for (ColumnBuffer column : columns) {
                column.appendNull();
            }
        }
    }

    /** The all-NULL row a left join pads misses with. */
    int nullRow() {
        if (!padded) {
            throw new IllegalStateException("an inner join table has no NULL row");
        }
        return rows;
    }

    boolean padded() {
        return padded;
    }

    private void link(int key) {
        if (key >= head.length) {
            int size = Math.max(key + 1, head.length * 2);
            int old = head.length;
            head = Arrays.copyOf(head, size);
            tail = Arrays.copyOf(tail, size);
            Arrays.fill(head, old, size, -1);
        }
        if (rows >= next.length) {
            next = Arrays.copyOf(next, Math.max(1024, next.length * 2));
        }
        int row = rows++;
        next[row] = -1;
        if (head[key] < 0) {
            head[key] = row;
        } else {
            next[tail[key]] = row;
        }
        tail[key] = row;
    }

    /** NULL never equals anything, so those rows cannot match. */
    static int nonNullKeys(VectorBatch batch, int[] keyColumns, int[] out) {
        int n = batch.selectedCount();
        int[] sel = batch.selection();
        int k = 0;
        outer:
        for (int i = 0; i < n; i++) {
            int row = sel == null ? i : sel[i];
            for (int column : keyColumns) {
                ColumnVector key = batch.column(column);
                if (key.mayHaveNulls() && key.isNull(row)) {
                    continue outer;
                }
            }
            out[k++] = row;
        }
        return k;
    }

    /** The first build row matching a probe row, or -1. */
    int first(VectorBatch batch, int row, int[] probeColumns) {
        int key = keys.find(batch, row, probeColumns);
        return key < 0 ? -1 : head[key];
    }

    /** The next build row with the same key, or -1. */
    int after(int row) {
        return next[row];
    }

    /** Writes matched build rows into out, from column at onwards. */
    void gather(int[] matches, int from, int n, VectorBatch out, int at) {
        for (int c = 0; c < columns.length; c++) {
            columns[c].gather(matches, from, n, out.column(at + c));
        }
    }

    @Override
    public String toString() {
        return "JoinTable" + keyNames;
    }
}
