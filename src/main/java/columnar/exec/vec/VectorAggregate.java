package columnar.exec.vec;

import columnar.exec.agg.Aggregate;
import columnar.exec.agg.AggregateFunction;
import columnar.expr.vec.DoubleCompiler;
import columnar.expr.vec.DoubleKernel;
import columnar.expr.vec.RunningSum;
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
import java.util.List;
import java.util.function.IntSupplier;

/** Ungrouped aggregation over batches, yielding one row. */
public final class VectorAggregate implements PartialAggregate<VectorAggregate> {

    private final VectorOperator child;
    private final List<Aggregate> aggregates;
    private final Schema schema;
    private Folder[] folders;
    private boolean drained;
    private boolean produced;

    public VectorAggregate(VectorOperator child, List<Aggregate> aggregates) {
        if (aggregates.isEmpty()) {
            throw new IllegalArgumentException("an aggregate needs at least one function");
        }
        this.child = child;
        this.aggregates = List.copyOf(aggregates);
        List<Field> fields = new ArrayList<>(aggregates.size());
        for (Aggregate aggregate : this.aggregates) {
            fields.add(Field.of(aggregate.name(), aggregate.resultType(child.schema())));
        }
        this.schema = Schema.of(fields);
        this.folders = build();
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        child.open();
        folders = build();
        drained = false;
        produced = false;
    }

    /** Drains the child on the first call, then ends. */
    @Override
    public VectorBatch next() {
        if (produced) {
            return null;
        }
        produced = true;
        if (!drained) {
            accumulate(null);
        }
        return oneRow();
    }

    /** One row has no order, so morsels are ignored. */
    @Override
    public void accumulate(IntSupplier morsel) {
        drained = true;
        VectorBatch batch;
        while ((batch = child.next()) != null) {
            for (Folder folder : folders) {
                folder.fold(batch);
            }
        }
    }

    @Override
    public void merge(List<VectorAggregate> others) {
        for (VectorAggregate other : others) {
            for (int i = 0; i < folders.length; i++) {
                folders[i].merge(other.folders[i]);
            }
        }
    }

    private VectorBatch oneRow() {
        VectorBatch out = VectorBatch.allocate(schema, 1);
        out.setRowCount(1);
        for (int i = 0; i < folders.length; i++) {
            Object value = folders[i].result();
            if (out.column(i) instanceof StringVector strings) {
                if (value == null) {
                    strings.appendNull();
                } else {
                    strings.append((String) value);
                }
                continue;
            }
            if (value == null) {
                out.column(i).setNull(0);
                continue;
            }
            switch (schema.type(i)) {
                case DOUBLE -> ((DoubleVector) out.column(i)).set(0, (Double) value);
                case INT64, DECIMAL -> ((LongVector) out.column(i)).set(0, (Long) value);
                case INT32, DATE -> ((IntVector) out.column(i)).set(0, (Integer) value);
                case BOOLEAN -> ((BooleanVector) out.column(i)).set(0, (Boolean) value);
                default -> throw new IllegalStateException("no writer for " + schema.type(i));
            }
        }
        return out;
    }


    private Folder[] build() {
        Folder[] built = new Folder[aggregates.size()];
        for (int i = 0; i < built.length; i++) {
            built[i] = folder(aggregates.get(i));
        }
        return built;
    }

    /** Double SUM and AVG stay in a register. */
    private Folder folder(Aggregate aggregate) {
        AggregateFunction function = aggregate.function();
        if (function == AggregateFunction.COUNT_STAR) {
            return new RowCount();
        }
        Schema input = child.schema();
        boolean doubleSum = (function == AggregateFunction.SUM || function == AggregateFunction.AVG)
                && aggregate.input().type(input) == DataType.DOUBLE;
        if (doubleSum && DoubleCompiler.supports(aggregate.input(), input)) {
            return new ExpressionSum(DoubleCompiler.compile(aggregate.input(), input),
                    function == AggregateFunction.AVG);
        }
        return new SingleGroup(GroupFolder.forAggregate(aggregate, input));
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public String toString() {
        return "VectorAggregate" + aggregates;
    }

    private interface Folder {
        void fold(VectorBatch batch);

        void merge(Folder other);

        Object result();
    }

    private static final class RowCount implements Folder {
        private long count;

        @Override
        public void fold(VectorBatch batch) {
            count += batch.selectedCount();
        }

        @Override
        public void merge(Folder other) {
            count += ((RowCount) other).count;
        }

        @Override
        public Object result() {
            return count;
        }
    }

    /** SUM or AVG over any compiled double expression. */
    private static final class ExpressionSum implements Folder {
        private final DoubleKernel kernel;
        private final boolean mean;
        private final RunningSum state = new RunningSum();
        private double[] values = new double[0];
        private boolean[] valid = new boolean[0];

        ExpressionSum(DoubleKernel kernel, boolean mean) {
            this.kernel = kernel;
            this.mean = mean;
        }

        @Override
        public void fold(VectorBatch batch) {
            int rows = batch.selectedCount();
            if (values.length < rows) {
                values = new double[rows];
                valid = new boolean[rows];
            }
            boolean all = kernel.evaluate(batch, batch.selection(), rows, values, valid);
            state.addValues(values, valid, all, rows);
        }

        @Override
        public void merge(Folder other) {
            state.merge(((ExpressionSum) other).state);
        }

        @Override
        public Object result() {
            return mean ? state.mean() : state.result();
        }
    }

    /** A grouped folder run as one group. */
    private static final class SingleGroup implements Folder {
        private final GroupFolder inner;
        private int[] zeros = new int[0];

        SingleGroup(GroupFolder inner) {
            this.inner = inner;
            inner.ensure(1);
        }

        @Override
        public void fold(VectorBatch batch) {
            int rows = batch.selectedCount();
            if (zeros.length < rows) {
                zeros = new int[rows];
            }
            inner.fold(batch, zeros, rows);
        }

        @Override
        public void merge(Folder other) {
            inner.merge(((SingleGroup) other).inner, new int[1], 1);
        }

        @Override
        public Object result() {
            return inner.result(0);
        }
    }
}
