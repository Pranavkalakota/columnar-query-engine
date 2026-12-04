package columnar;

import columnar.types.Schema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public record QueryResult(Schema schema, List<List<Object>> rows) {

    public QueryResult {
        if (schema == null || rows == null) {
            throw new IllegalArgumentException("a result needs a schema and rows");
        }
        List<List<Object>> copy = new ArrayList<>(rows.size());
        for (List<Object> row : rows) {
            if (row.size() != schema.size()) {
                throw new IllegalArgumentException(
                        "row has " + row.size() + " values for " + schema.size() + " columns");
            }
            copy.add(Collections.unmodifiableList(new ArrayList<>(row)));
        }
        rows = Collections.unmodifiableList(copy);
    }

    public List<String> columnNames() {
        return schema.names();
    }

    public int rowCount() {
        return rows.size();
    }

    public Object value(int row, int column) {
        return rows.get(row).get(column);
    }
}
