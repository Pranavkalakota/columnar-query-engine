package columnar.exec.row;

import columnar.types.Field;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.List;

/** Picks columns as a view over the row, copying nothing. */
public final class RowSelect implements RowOperator {

    private final RowOperator child;
    private final int[] columns;
    private final Schema schema;
    private final View view = new View();

    public RowSelect(RowOperator child, List<String> names, List<String> sources) {
        if (names.size() != sources.size()) {
            throw new IllegalArgumentException(names.size() + " names for " + sources.size() + " columns");
        }
        this.child = child;
        Schema input = child.schema();
        this.columns = new int[sources.size()];
        List<Field> fields = new ArrayList<>(sources.size());
        for (int i = 0; i < columns.length; i++) {
            columns[i] = input.requireIndexOf(sources.get(i));
            Field source = input.field(columns[i]);
            fields.add(new Field(names.get(i), source.type(), source.nullable()));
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
    public Row next() {
        Row row = child.next();
        if (row == null) {
            return null;
        }
        view.row = row;
        return view;
    }

    @Override
    public void close() {
        child.close();
        view.row = null;
    }

    @Override
    public String toString() {
        return "Select" + schema.names();
    }

    private final class View implements Row {

        private Row row;

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public boolean isNull(int column) {
            return row.isNull(columns[column]);
        }

        @Override
        public int getInt(int column) {
            return row.getInt(columns[column]);
        }

        @Override
        public long getLong(int column) {
            return row.getLong(columns[column]);
        }

        @Override
        public double getDouble(int column) {
            return row.getDouble(columns[column]);
        }

        @Override
        public boolean getBoolean(int column) {
            return row.getBoolean(columns[column]);
        }

        @Override
        public String getString(int column) {
            return row.getString(columns[column]);
        }

        @Override
        public Object get(int column) {
            return row.get(columns[column]);
        }
    }
}
