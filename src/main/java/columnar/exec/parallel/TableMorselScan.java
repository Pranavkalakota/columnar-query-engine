package columnar.exec.parallel;

import columnar.exec.vec.VectorOperator;
import columnar.storage.InMemoryTable;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.VectorBatch;

/** One worker's scan: the batches of each morsel it claims. */
final class TableMorselScan implements VectorOperator {

    private final InMemoryTable table;
    private final MorselQueue.Cursor cursor;
    private final int perMorsel;
    private int nextBatch;
    private int endBatch;

    TableMorselScan(InMemoryTable table, int morselRows, MorselQueue.Cursor cursor) {
        this.table = table;
        this.cursor = cursor;
        this.perMorsel = batchesPerMorsel(table, morselRows);
    }

    private static int batchesPerMorsel(InMemoryTable table, int morselRows) {
        return Math.max(1, morselRows / Math.max(1, table.batchSize()));
    }

    static int morsels(InMemoryTable table, int morselRows) {
        return Math.ceilDiv(table.batchCount(), batchesPerMorsel(table, morselRows));
    }

    @Override
    public Schema schema() {
        return table.schema();
    }

    @Override
    public void open() {
        nextBatch = 0;
        endBatch = 0;
    }

    /** Wraps each batch, so selections never touch the shared one. */
    @Override
    public VectorBatch next() {
        if (nextBatch == endBatch) {
            int morsel = cursor.advance();
            if (morsel < 0) {
                return null;
            }
            nextBatch = morsel * perMorsel;
            endBatch = Math.min(nextBatch + perMorsel, table.batchCount());
        }
        VectorBatch shared = table.batch(nextBatch++);
        ColumnVector[] columns = new ColumnVector[schema().size()];
        for (int c = 0; c < columns.length; c++) {
            columns[c] = shared.column(c);
        }
        return VectorBatch.wrap(schema(), columns, shared.rowCount());
    }

    @Override
    public void close() {
    }
}
