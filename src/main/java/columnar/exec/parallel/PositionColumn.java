package columnar.exec.parallel;

import columnar.exec.sort.SortKey;
import columnar.exec.vec.VectorOperator;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;

/** Appends each row's place in single-threaded order, to break ties. */
final class PositionColumn implements VectorOperator {

    private static final String NAME = "\0position";

    private final VectorOperator child;
    private final MorselQueue.Cursor cursor;
    private final Schema schema;
    private final LongVector positions = new LongVector(0);
    private int morsel = -1;
    private long next;

    PositionColumn(VectorOperator child, MorselQueue.Cursor cursor) {
        this.child = child;
        this.cursor = cursor;
        List<Field> fields = new ArrayList<>(child.schema().fields());
        fields.add(Field.of(NAME, DataType.INT64));
        this.schema = Schema.of(fields);
    }

    /** The keys, then position, so no two rows ever tie. */
    static List<SortKey> total(List<SortKey> keys) {
        List<SortKey> out = new ArrayList<>(keys);
        out.add(SortKey.asc(NAME));
        return out;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        child.open();
    }

    /** Reuses one vector; the sorts above copy what they keep. */
    @Override
    public VectorBatch next() {
        VectorBatch batch = child.next();
        if (batch == null) {
            return null;
        }
        if (cursor.current() != morsel) {
            morsel = cursor.current();
            next = (long) morsel << 32;
        }
        positions.reset(batch.rowCount());
        long[] values = positions.values();
        int n = batch.selectedCount();
        int[] sel = batch.selection();
        for (int i = 0; i < n; i++) {
            values[sel == null ? i : sel[i]] = next++;
        }
        ColumnVector[] columns = new ColumnVector[schema.size()];
        for (int c = 0; c < columns.length - 1; c++) {
            columns[c] = batch.column(c);
        }
        columns[columns.length - 1] = positions;
        VectorBatch out = VectorBatch.wrap(schema, columns, batch.rowCount());
        if (sel != null) {
            out.select(sel, n);
        }
        return out;
    }

    @Override
    public void close() {
        child.close();
    }
}
