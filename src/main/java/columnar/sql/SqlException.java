package columnar.sql;

/** A SQL error, with the line and column it points at. */
public final class SqlException extends RuntimeException {

    private final int line;
    private final int column;

    public SqlException(String message, int line, int column) {
        super("line " + line + ", column " + column + ": " + message);
        this.line = line;
        this.column = column;
    }

    static SqlException at(Ast.Pos pos, String message) {
        return new SqlException(message, pos.line(), pos.column());
    }

    public int line() {
        return line;
    }

    public int column() {
        return column;
    }
}
