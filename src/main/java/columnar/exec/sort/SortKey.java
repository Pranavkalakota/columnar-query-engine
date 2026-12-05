package columnar.exec.sort;

/** One ORDER BY column; NULLs last by default, like DuckDB. */
public record SortKey(String column, boolean descending, boolean nullsFirst) {

    public SortKey {
        if (column == null || column.isBlank()) {
            throw new IllegalArgumentException("a sort key needs a column");
        }
    }

    public static SortKey asc(String column) {
        return new SortKey(column, false, false);
    }

    public static SortKey desc(String column) {
        return new SortKey(column, true, false);
    }

    public SortKey withNullsFirst() {
        return new SortKey(column, descending, true);
    }

    public SortKey withNullsLast() {
        return new SortKey(column, descending, false);
    }

    @Override
    public String toString() {
        return column + (descending ? " DESC" : "") + (nullsFirst ? " NULLS FIRST" : "");
    }
}
