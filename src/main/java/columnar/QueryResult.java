package columnar;

import columnar.types.Schema;
import java.util.List;

/** A finished query's rows, boxed, with DATE shown as LocalDate. */
public record QueryResult(Schema schema, List<List<Object>> rows) {

    public QueryResult {
        rows = List.copyOf(rows);
    }

    public int rowCount() {
        return rows.size();
    }

    /** One cell, as the oracle would see it. */
    public Object value(int row, int column) {
        return rows.get(row).get(column);
    }

    public List<String> columnNames() {
        return schema.names();
    }
}
