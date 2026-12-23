package columnar.exec.vec;

import columnar.types.Ordering;
import columnar.types.DataType;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.ColumnVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import java.util.Arrays;

/** A growable copy of one column. */
abstract class ColumnBuffer {

    protected boolean[] nulls = new boolean[1024];
    protected boolean anyNull;
    protected int size;

    static ColumnBuffer create(DataType type) {
        return switch (type) {
            case INT32, DATE -> new Ints();
            case INT64, DECIMAL -> new Longs();
            case DOUBLE -> new Doubles();
            case BOOLEAN -> new Booleans();
            case VARCHAR -> new StringColumnBuffer();
        };
    }

    /** One empty buffer per column. */
    static ColumnBuffer[] forSchema(Schema schema) {
        ColumnBuffer[] buffers = new ColumnBuffer[schema.size()];
        for (int c = 0; c < buffers.length; c++) {
            buffers[c] = create(schema.type(c));
        }
        return buffers;
    }

    boolean isNull(int i) {
        return nulls[i];
    }

    /** Copies the selected rows onto the end. */
    void appendAll(ColumnVector v, int[] sel, int n) {
        reserve(size + n);
        if (nulls.length < size + n) {
            nulls = Arrays.copyOf(nulls, Math.max(size + n, nulls.length * 2));
        }
        boolean checkNulls = v.mayHaveNulls();
        for (int i = 0; i < n; i++) {
            int row = sel == null ? i : sel[i];
            if (checkNulls && v.isNull(row)) {
                nulls[size] = true;
                anyNull = true;
            }
            copy(v, row, size);
            size++;
        }
    }

    /** Appends one NULL entry. */
    void appendNull() {
        reserve(size + 1);
        if (nulls.length < size + 1) {
            nulls = Arrays.copyOf(nulls, nulls.length * 2);
        }
        nulls[size] = true;
        anyNull = true;
        padNull(size);
        size++;
    }

    /** Gives a NULL entry whatever value the layout needs. */
    void padNull(int at) {
    }

    /** Marks the NULL rows of a gathered batch. */
    protected void markNulls(int[] order, int from, int n, ColumnVector out) {
        for (int r = 0; r < n; r++) {
            if (nulls[order[from + r]]) {
                out.setNull(r);
            }
        }
    }

    /** Ensures room for this many entries. */
    abstract void reserve(int needed);

    abstract void copy(ColumnVector v, int row, int at);

    /** Compares two non-null entries. */
    abstract int compare(int i, int j);

    /** Signs of v's rows against entry j; NULLs get junk. */
    abstract void compareEach(ColumnVector v, int[] rows, int n, int j, int[] out);

    /** Writes entries order[from..from+n) into rows 0..n of out. */
    abstract void gather(int[] order, int from, int n, ColumnVector out);

    static int grown(int length, int needed) {
        return Math.max(needed, length * 2);
    }

    private static final class Ints extends ColumnBuffer {
        private int[] values = new int[1024];

        @Override
        void reserve(int needed) {
            if (values.length < needed) {
                values = Arrays.copyOf(values, grown(values.length, needed));
            }
        }

        @Override
        void copy(ColumnVector v, int row, int at) {
            values[at] = ((IntVector) v).get(row);
        }

        @Override
        int compare(int i, int j) {
            return Integer.compare(values[i], values[j]);
        }

        @Override
        void compareEach(ColumnVector v, int[] rows, int n, int j, int[] out) {
            int[] source = ((IntVector) v).values();
            int pivot = values[j];
            for (int i = 0; i < n; i++) {
                out[i] = Integer.compare(source[rows[i]], pivot);
            }
        }

        @Override
        void gather(int[] order, int from, int n, ColumnVector out) {
            int[] target = ((IntVector) out).values();
            for (int r = 0; r < n; r++) {
                target[r] = values[order[from + r]];
            }
            if (anyNull) {
                markNulls(order, from, n, out);
            }
        }
    }

    private static final class Longs extends ColumnBuffer {
        private long[] values = new long[1024];

        @Override
        void reserve(int needed) {
            if (values.length < needed) {
                values = Arrays.copyOf(values, grown(values.length, needed));
            }
        }

        @Override
        void copy(ColumnVector v, int row, int at) {
            values[at] = ((LongVector) v).get(row);
        }

        @Override
        int compare(int i, int j) {
            return Long.compare(values[i], values[j]);
        }

        @Override
        void compareEach(ColumnVector v, int[] rows, int n, int j, int[] out) {
            long[] source = ((LongVector) v).values();
            long pivot = values[j];
            for (int i = 0; i < n; i++) {
                out[i] = Long.compare(source[rows[i]], pivot);
            }
        }

        @Override
        void gather(int[] order, int from, int n, ColumnVector out) {
            long[] target = ((LongVector) out).values();
            for (int r = 0; r < n; r++) {
                target[r] = values[order[from + r]];
            }
            if (anyNull) {
                markNulls(order, from, n, out);
            }
        }
    }

    private static final class Doubles extends ColumnBuffer {
        private double[] values = new double[1024];

        @Override
        void reserve(int needed) {
            if (values.length < needed) {
                values = Arrays.copyOf(values, grown(values.length, needed));
            }
        }

        @Override
        void copy(ColumnVector v, int row, int at) {
            values[at] = ((DoubleVector) v).get(row);
        }

        @Override
        int compare(int i, int j) {
            return Ordering.compareDoubles(values[i], values[j]);
        }

        @Override
        void compareEach(ColumnVector v, int[] rows, int n, int j, int[] out) {
            double[] source = ((DoubleVector) v).values();
            double pivot = values[j];
            for (int i = 0; i < n; i++) {
                out[i] = Ordering.compareDoubles(source[rows[i]], pivot);
            }
        }

        @Override
        void gather(int[] order, int from, int n, ColumnVector out) {
            double[] target = ((DoubleVector) out).values();
            for (int r = 0; r < n; r++) {
                target[r] = values[order[from + r]];
            }
            if (anyNull) {
                markNulls(order, from, n, out);
            }
        }
    }

    private static final class Booleans extends ColumnBuffer {
        private boolean[] values = new boolean[1024];

        @Override
        void reserve(int needed) {
            if (values.length < needed) {
                values = Arrays.copyOf(values, grown(values.length, needed));
            }
        }

        @Override
        void copy(ColumnVector v, int row, int at) {
            values[at] = ((BooleanVector) v).get(row);
        }

        @Override
        int compare(int i, int j) {
            return Boolean.compare(values[i], values[j]);
        }

        @Override
        void compareEach(ColumnVector v, int[] rows, int n, int j, int[] out) {
            BooleanVector source = (BooleanVector) v;
            for (int i = 0; i < n; i++) {
                out[i] = Boolean.compare(source.get(rows[i]), values[j]);
            }
        }

        @Override
        void gather(int[] order, int from, int n, ColumnVector out) {
            BooleanVector target = (BooleanVector) out;
            for (int r = 0; r < n; r++) {
                target.set(r, values[order[from + r]]);
            }
            if (anyNull) {
                markNulls(order, from, n, out);
            }
        }
    }
}
