package columnar.exec.vec;

import columnar.expr.Expr;
import columnar.expr.vec.DoubleCompiler;
import columnar.expr.vec.DoubleKernel;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;

public final class VectorProject implements VectorOperator {

    private final VectorOperator child;
    private final List<Expr> expressions;
    private final Schema schema;
    private final int[] passThrough;
    private final DoubleKernel[] kernels;
    private final DoubleVector[] computed;
    private final ColumnVector[] columns;
    private double[] values = new double[0];
    private boolean[] valid = new boolean[0];

    public VectorProject(VectorOperator child, List<String> names, List<Expr> expressions) {
        if (names.size() != expressions.size()) {
            throw new IllegalArgumentException(names.size() + " names for " + expressions.size() + " expressions");
        }
        this.child = child;
        this.expressions = List.copyOf(expressions);
        Schema input = child.schema();
        int width = expressions.size();
        this.passThrough = new int[width];
        this.kernels = new DoubleKernel[width];
        this.computed = new DoubleVector[width];
        this.columns = new ColumnVector[width];
        List<Field> fields = new ArrayList<>(width);
        for (int i = 0; i < width; i++) {
            Expr expr = expressions.get(i);
            if (expr instanceof Expr.ColumnRef ref) {
                passThrough[i] = input.requireIndexOf(ref.name());
                Field source = input.field(passThrough[i]);
                fields.add(new Field(names.get(i), source.type(), source.nullable()));
                continue;
            }
            DataType type = expr.type(input);
            if (type != DataType.DOUBLE) {
                throw new UnsupportedOperationException("no kernel to project " + type + ": " + expr);
            }
            passThrough[i] = -1;
            kernels[i] = DoubleCompiler.compile(expr, input);
            computed[i] = new DoubleVector(0);
            fields.add(Field.of(names.get(i), DataType.DOUBLE));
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
        VectorBatch in = child.next();
        if (in == null) {
            return null;
        }
        int rows = in.rowCount();
        int n = in.selectedCount();
        int[] sel = in.selection();
        for (int i = 0; i < columns.length; i++) {
            if (passThrough[i] >= 0) {
                columns[i] = in.column(passThrough[i]);
            } else {
                columns[i] = evaluate(i, in, rows, sel, n);
            }
        }
        VectorBatch out = VectorBatch.wrap(schema, columns, rows);
        if (sel != null) {
            out.select(sel, n);
        }
        return out;
    }

    private DoubleVector evaluate(int i, VectorBatch in, int rows, int[] sel, int n) {
        DoubleVector out = computed[i];
        out.reset(rows);
        if (values.length < n) {
            values = new double[n];
            valid = new boolean[n];
        }
        boolean all = kernels[i].evaluate(in, sel, n, values, valid);
        double[] target = out.values();
        if (sel == null) {
            System.arraycopy(values, 0, target, 0, n);
        } else {
            for (int p = 0; p < n; p++) {
                target[sel[p]] = values[p];
            }
        }
        if (!all) {
            for (int p = 0; p < n; p++) {
                if (!valid[p]) {
                    out.setNull(sel == null ? p : sel[p]);
                }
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
