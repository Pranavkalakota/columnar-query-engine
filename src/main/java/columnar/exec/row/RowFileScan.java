package columnar.exec.row;

import columnar.exec.vec.VectorFileScan;
import columnar.types.Schema;
import columnar.vector.VectorBatch;

/** Hands out a colfile scan's batches row by row. */
public final class RowFileScan implements RowOperator {

    private final VectorFileScan input;
    private final boolean boxed;
    private VectorBatch batch;
    private BatchRow cursor;
    private int rowInBatch;

    public RowFileScan(VectorFileScan input, boolean boxed) {
        this.input = input;
        this.boxed = boxed;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public void open() {
        input.open();
        batch = null;
        cursor = null;
        rowInBatch = 0;
    }

    @Override
    public Row next() {
        while (batch == null || rowInBatch == batch.rowCount()) {
            batch = input.next();
            rowInBatch = 0;
            if (batch == null) {
                return null;
            }
            if (cursor == null) {
                cursor = new BatchRow(batch);
            }
        }
        int row = rowInBatch++;
        if (boxed) {
            return box(row);
        }
        cursor.position(row);
        return cursor;
    }

    private ObjectRow box(int row) {
        ObjectRow out = new ObjectRow(schema());
        for (int c = 0; c < schema().size(); c++) {
            out.set(c, BoxedRowScan.box(batch.column(c), row, schema().type(c)));
        }
        return out;
    }

    @Override
    public void close() {
        input.close();
        batch = null;
        cursor = null;
    }
}
