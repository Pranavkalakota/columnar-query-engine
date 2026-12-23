package columnar.exec.vec;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.IntSort;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntSupplier;

/** Hash aggregation: one row per distinct key. */
public final class VectorGroupedAggregate implements PartialAggregate<VectorGroupedAggregate> {

    private final VectorOperator child;
    private final List<String> keyNames;
    private final List<Aggregate> aggregates;
    private final Schema schema;
    private final int batchSize;
    private GroupKeys keys;
    private GroupFolder[] folders;
    /** Morsel and local ordinal of each group's first row. */
    private long[] births = new long[0];
    /** Groups in output order; null means table order. */
    private int[] order;
    private boolean drained;
    private int emitted;

    public VectorGroupedAggregate(VectorOperator child, List<String> keyNames,
            List<Aggregate> aggregates, int batchSize) {
        if (aggregates.isEmpty()) {
            throw new IllegalArgumentException("an aggregate needs at least one function");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        this.child = child;
        this.keyNames = List.copyOf(keyNames);
        this.aggregates = List.copyOf(aggregates);
        this.batchSize = batchSize;
        this.keys = new GroupKeys(child.schema(), this.keyNames);
        this.folders = build();
        List<Field> fields = new ArrayList<>(keys.schema().fields());
        for (Aggregate aggregate : this.aggregates) {
            fields.add(Field.of(aggregate.name(), aggregate.resultType(child.schema())));
        }
        this.schema = Schema.of(fields);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        child.open();
        keys = new GroupKeys(child.schema(), keyNames);
        folders = build();
        order = null;
        drained = false;
        emitted = 0;
    }

    /** Builds the table on the first call, then emits it. */
    @Override
    public VectorBatch next() {
        if (!drained) {
            accumulate(null);
        }
        if (emitted >= keys.groupCount()) {
            return null;
        }
        int rows = Math.min(batchSize, keys.groupCount() - emitted);
        VectorBatch out = VectorBatch.allocate(schema, rows);
        out.setRowCount(rows);
        int keyCount = keys.schema().size();
        for (int row = 0; row < rows; row++) {
            int group = order == null ? emitted + row : order[emitted + row];
            keys.writeKey(group, out, row);
            for (int i = 0; i < folders.length; i++) {
                write(out, keyCount + i, row, folders[i].result(group));
            }
        }
        emitted += rows;
        return out;
    }

    /** Rows are written in order, so strings can append. */
    private void write(VectorBatch out, int column, int row, Object value) {
        if (out.column(column) instanceof StringVector strings) {
            if (value == null) {
                strings.appendNull();
            } else {
                strings.append((String) value);
            }
            return;
        }
        if (value == null) {
            out.column(column).setNull(row);
            return;
        }
        switch (schema.type(column)) {
            case DOUBLE -> ((DoubleVector) out.column(column)).set(row, (Double) value);
            case INT64, DECIMAL -> ((LongVector) out.column(column)).set(row, (Long) value);
            case INT32, DATE -> ((IntVector) out.column(column)).set(row, (Integer) value);
            case BOOLEAN -> ((BooleanVector) out.column(column)).set(row, (Boolean) value);
            default -> throw new IllegalStateException("no writer for " + schema.type(column));
        }
    }


    /** A null morsel means one worker, whose order already stands. */
    @Override
    public void accumulate(IntSupplier morsel) {
        drained = true;
        VectorBatch batch;
        while ((batch = child.next()) != null) {
            int rows = batch.selectedCount();
            if (rows == 0) {
                continue;
            }
            int known = keys.groupCount();
            int[] ordinals = keys.ordinalsFor(batch);
            if (morsel != null) {
                ensureBirths();
                for (int g = known; g < keys.groupCount(); g++) {
                    births[g] = (long) morsel.getAsInt() << 32 | g;
                }
            }
            for (GroupFolder folder : folders) {
                folder.ensure(keys.groupCount());
                folder.fold(batch, ordinals, rows);
            }
        }
    }

    /** Orders groups by first row, as one worker would. */
    @Override
    public void merge(List<VectorGroupedAggregate> others) {
        for (VectorGroupedAggregate other : others) {
            int known = keys.groupCount();
            int[] groupOf = keys.absorb(other.keys);
            ensureBirths();
            for (int i = 0; i < groupOf.length; i++) {
                int g = groupOf[i];
                births[g] = g < known ? Math.min(births[g], other.births[i]) : other.births[i];
            }
            for (int f = 0; f < folders.length; f++) {
                folders[f].ensure(keys.groupCount());
                folders[f].merge(other.folders[f], groupOf, groupOf.length);
            }
        }
        order = new int[keys.groupCount()];
        Arrays.setAll(order, i -> i);
        IntSort.sort(order, order.length, (a, b) -> Long.compare(births[a], births[b]));
    }

    private void ensureBirths() {
        if (births.length < keys.groupCount()) {
            births = Arrays.copyOf(births, Math.max(keys.groupCount(), births.length * 2));
        }
    }

    private GroupFolder[] build() {
        GroupFolder[] built = new GroupFolder[aggregates.size()];
        for (int i = 0; i < built.length; i++) {
            built[i] = folder(aggregates.get(i));
        }
        return built;
    }

    private GroupFolder folder(Aggregate aggregate) {
        return GroupFolder.forAggregate(aggregate, child.schema());
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public String toString() {
        return "VectorGroupedAggregate(by " + keyNames + ", " + aggregates + ")";
    }
}
