package columnar.exec.vec;

import columnar.expr.Expr;
import columnar.expr.RowEvaluator;
import columnar.expr.vec.DoubleCompiler;
import columnar.expr.vec.DoubleKernel;
import columnar.expr.vec.LongCompiler;
import columnar.expr.vec.LongKernel;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;

/** Picks and computes columns, keeping the input's selection. */
public final class VectorProject implements VectorOperator {

    private final VectorOperator child;
    private final List<Expr> expressions;
    private final Schema schema;
    private final int[] passThrough;
    private final DoubleKernel[] kernels;
    private final LongKernel[] decimals;
    private final RowColumns[] fallbacks;
    private long[] longs = new long[0];
    private double[] values = new double[0];
    private boolean[] valid = new boolean[0];

    /** Columns pass through; doubles use kernels, others go row-wise. */
    public VectorProject(VectorOperator child, List<String> names, List<Expr> expressions) {
        if (names.size() != expressions.size()) {
            throw new IllegalArgumentException(names.size() + " names for " + expressions.size() + " expressions");
        }
        this.child = child;
        this.expressions = List.copyOf(expressions);
        Schema input = child.schema();
        this.passThrough = new int[expressions.size()];
        this.kernels = new DoubleKernel[expressions.size()];
        this.decimals = new LongKernel[expressions.size()];
        this.fallbacks = new RowColumns[expressions.size()];
        List<Field> fields = new ArrayList<>();
        for (int i = 0; i < expressions.size(); i++) {
            Expr expr = expressions.get(i);
            if (expr instanceof Expr.ColumnRef ref) {
                passThrough[i] = input.requireIndexOf(ref.name());
            } else {
                passThrough[i] = -1;
                kernels[i] = doubleKernel(expr, input);
                decimals[i] = decimalKernel(expr, input);
                if (kernels[i] == null && decimals[i] == null) {
                    fallbacks[i] = new RowColumns(new RowEvaluator(expr, input));
                }
            }
            fields.add(expr.field(names.get(i), input));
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
    }

    @Override
    public VectorBatch next() {
        VectorBatch batch = child.next();
        if (batch == null) {
            return null;
        }
        int rows = batch.rowCount();
        int n = batch.selectedCount();
        int[] sel = batch.selection();
        ColumnVector[] columns = new ColumnVector[passThrough.length];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = passThrough[i] >= 0 ? batch.column(passThrough[i])
                    : kernels[i] != null ? compute(kernels[i], batch, rows, sel, n)
                    : decimals[i] != null ? compute(decimals[i], batch, rows, sel, n) : fallbacks[i].compute(batch);
        }
        VectorBatch out = VectorBatch.wrap(schema, columns, rows);
        if (sel != null) {
            out.select(sel, n);
        }
        return out;
    }

    /** A double kernel, or null when the fallback is needed. */
    private static DoubleKernel doubleKernel(Expr expr, Schema input) {
        if (expr.type(input) != DataType.DOUBLE) {
            return null;
        }
        try {
            return DoubleCompiler.compile(expr, input);
        } catch (UnsupportedOperationException noKernel) {
            return null;
        }
    }

    private static LongKernel decimalKernel(Expr expr, Schema input) {
        if (expr.type(input) != DataType.DECIMAL) {
            return null;
        }
        try {
            return LongCompiler.compile(expr, input);
        } catch (UnsupportedOperationException noKernel) {
            return null;
        }
    }

    private LongVector compute(LongKernel kernel, VectorBatch batch, int rows, int[] sel, int n) {
        if (longs.length < n) {
            longs = new long[n];
            valid = new boolean[Math.max(n, valid.length)];
        }
        boolean all = kernel.evaluate(batch, sel, n, longs, valid);
        LongVector out = new LongVector(rows);
        long[] target = out.values();
        for (int i = 0; i < n; i++) {
            int row = sel == null ? i : sel[i];
            target[row] = longs[i];
            if (!all && !valid[i]) {
                out.setNull(row);
            }
        }
        return out;
    }

    /** Writes values back to their rows, keeping the selection. */
    private DoubleVector compute(DoubleKernel kernel, VectorBatch batch, int rows, int[] sel, int n) {
        if (values.length < n) {
            values = new double[n];
            valid = new boolean[n];
        }
        boolean all = kernel.evaluate(batch, sel, n, values, valid);
        DoubleVector out = new DoubleVector(rows);
        double[] target = out.values();
        for (int i = 0; i < n; i++) {
            int row = sel == null ? i : sel[i];
            target[row] = values[i];
            if (!all && !valid[i]) {
                out.setNull(row);
            }
        }
        return out;
    }

    @Override
    public void close() {
        child.close();
    }

    @Override
    public String toString() {
        return "VectorProject" + expressions;
    }
}
