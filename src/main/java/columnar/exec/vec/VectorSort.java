package columnar.exec.vec;

import columnar.exec.sort.IntSort;
import columnar.exec.sort.SortKey;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.List;

/** Batch ORDER BY: buffers columns, sorts a permutation, gathers. */
public final class VectorSort implements VectorOperator {

    private final VectorOperator child;
    private final List<SortKey> keys;
    private final BufferOrder keyOrder;
    private final int batchSize;
    private ColumnBuffer[] buffers;
    private int[] order = new int[0];
    private int rows;
    private int emitted;
    private boolean drained;

    public VectorSort(VectorOperator child, List<SortKey> keys, int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        this.child = child;
        this.keys = List.copyOf(keys);
        this.batchSize = batchSize;
        this.keyOrder = new BufferOrder(child.schema(), this.keys);
        this.buffers = ColumnBuffer.forSchema(child.schema());
    }

    @Override
    public Schema schema() {
        return child.schema();
    }

    @Override
    public void open() {
        child.open();
        buffers = ColumnBuffer.forSchema(child.schema());
        rows = 0;
        emitted = 0;
        drained = false;
    }

    /** Sorts on the first call, then emits in batches. */
    @Override
    public VectorBatch next() {
        if (!drained) {
            drain();
            sort();
            drained = true;
        }
        if (emitted >= rows) {
            return null;
        }
        int n = Math.min(batchSize, rows - emitted);
        VectorBatch out = VectorBatch.allocate(schema(), n);
        out.setRowCount(n);
        for (int c = 0; c < buffers.length; c++) {
            buffers[c].gather(order, emitted, n, out.column(c));
        }
        emitted += n;
        return out;
    }

    /** Copies everything, so upstream may reuse its batches. */
    private void drain() {
        VectorBatch batch;
        while ((batch = child.next()) != null) {
            int n = batch.selectedCount();
            for (int c = 0; c < buffers.length; c++) {
                buffers[c].appendAll(batch.column(c), batch.selection(), n);
            }
            rows += n;
        }
    }

    private void sort() {
        if (order.length < rows) {
            order = new int[rows];
        }
        for (int i = 0; i < rows; i++) {
            order[i] = i;
        }
        IntSort.sort(order, rows, (i, j) -> keyOrder.compare(buffers, i, j));
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public String toString() {
        return "VectorSort" + keys;
    }
}
