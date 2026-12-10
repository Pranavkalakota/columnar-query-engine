package columnar.exec.vec;

import columnar.exec.sort.IntHeap;
import columnar.exec.sort.IntSort;
import columnar.exec.sort.SortKey;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.Arrays;
import java.util.List;

/** ORDER BY with LIMIT: keeps only the best n rows. */
public final class VectorTopN implements VectorOperator {

    /** Rows that may be dead before buffers are compacted. */
    private static final int SLACK = 4096;

    private final VectorOperator child;
    private final List<SortKey> keys;
    private final BufferOrder keyOrder;
    private final long limit;
    private final int batchSize;
    private ColumnBuffer[] buffers;
    /** Buffered rows, dead ones included. */
    private int rows;
    /** Indexes of the kept rows, worst on top once full. */
    private int[] heap = new int[0];
    private int size;
    private int[] winners = new int[0];
    private int emitted;
    private boolean drained;

    public VectorTopN(VectorOperator child, List<SortKey> keys, long limit, int batchSize) {
        if (limit < 0) {
            throw new IllegalArgumentException("a limit cannot be negative: " + limit);
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        this.child = child;
        this.keys = List.copyOf(keys);
        this.limit = limit;
        this.batchSize = batchSize;
        this.keyOrder = new BufferOrder(child.schema(), this.keys);
    }

    @Override
    public Schema schema() {
        return child.schema();
    }

    @Override
    public void open() {
        child.open();
        buffers = ColumnBuffer.forSchema(schema());
        rows = 0;
        size = 0;
        emitted = 0;
        drained = limit == 0;
    }

    /** Reads everything on the first call, unless n is zero. */
    @Override
    public VectorBatch next() {
        if (!drained) {
            VectorBatch batch;
            while ((batch = child.next()) != null) {
                take(batch);
            }
            IntSort.sort(heap, size, this::compare);
            drained = true;
        }
        if (emitted >= size) {
            return null;
        }
        VectorBatch out = gather(emitted, Math.min(batchSize, size - emitted));
        emitted += out.rowCount();
        return out;
    }

    private void take(VectorBatch batch) {
        int[] rowsIn = batch.selection();
        int n = batch.selectedCount();
        if (size == limit) {
            if (winners.length < n) {
                winners = new int[n];
            }
            n = keyOrder.selectBefore(buffers, heap[0], batch, winners);
            rowsIn = winners;
        }
        for (int c = 0; c < buffers.length; c++) {
            buffers[c].appendAll(batch.column(c), rowsIn, n);
        }
        for (int i = 0; i < n; i++) {
            offer(rows++);
        }
        if (rows - size > Math.max(size, SLACK)) {
            compact();
        }
    }

    private void offer(int index) {
        if (size < limit) {
            if (size == heap.length) {
                heap = Arrays.copyOf(heap, Math.max(16, size * 2));
            }
            heap[size++] = index;
            if (size == limit) {
                IntHeap.heapify(heap, size, this::compare);
            }
        } else if (compare(index, heap[0]) < 0) {
            IntHeap.replaceTop(heap, size, index, this::compare);
        }
    }

    /** A lower index arrived earlier, so it wins ties. */
    private int compare(int i, int j) {
        int c = keyOrder.compare(buffers, i, j);
        return c != 0 ? c : Integer.compare(i, j);
    }

    /** Drops dead rows, keeping the rest in arrival order. */
    private void compact() {
        Arrays.sort(heap, 0, size);
        VectorBatch kept = gather(0, size);
        buffers = ColumnBuffer.forSchema(schema());
        for (int c = 0; c < buffers.length; c++) {
            buffers[c].appendAll(kept.column(c), null, size);
        }
        for (int i = 0; i < size; i++) {
            heap[i] = i;
        }
        rows = size;
        IntHeap.heapify(heap, size, this::compare);
    }

    private VectorBatch gather(int from, int n) {
        VectorBatch out = VectorBatch.allocate(schema(), n);
        out.setRowCount(n);
        for (int c = 0; c < buffers.length; c++) {
            buffers[c].gather(heap, from, n, out.column(c));
        }
        return out;
    }

    /** Rows held in memory, for tests. */
    int bufferedRows() {
        return rows;
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public String toString() {
        return "VectorTopN(" + limit + ")" + keys;
    }
}
