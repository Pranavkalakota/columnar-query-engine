package columnar.cli;

import columnar.QueryResult;
import columnar.types.DataType;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

/** Prints query results as an aligned text table. */
public final class ResultPrinter {

    private final int maxRows;

    public ResultPrinter(int maxRows) {
        this.maxRows = maxRows;
    }

    public void print(QueryResult result, PrintStream out) {
        List<String> names = result.columnNames();
        int shown = Math.min(result.rowCount(), maxRows);
        List<String[]> cells = new ArrayList<>();
        int[] widths = new int[names.size()];
        for (int c = 0; c < names.size(); c++) {
            widths[c] = width(names.get(c));
        }
        for (int r = 0; r < shown; r++) {
            String[] row = new String[names.size()];
            for (int c = 0; c < names.size(); c++) {
                row[c] = format(result.value(r, c));
                widths[c] = Math.max(widths[c], width(row[c]));
            }
            cells.add(row);
        }
        String rule = rule(widths);
        out.println(rule);
        out.println(line(names.toArray(String[]::new), widths, result, true));
        out.println(rule);
        for (String[] row : cells) {
            out.println(line(row, widths, result, false));
        }
        out.println(rule);
        String more = result.rowCount() > shown ? ", " + shown + " shown" : "";
        out.printf("%,d row%s%s%n", result.rowCount(), result.rowCount() == 1 ? "" : "s", more);
    }

    static String format(Object value) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof Double d && d == Math.rint(d) && Math.abs(d) < 1e15) {
            return String.format("%.1f", d);
        }
        return String.valueOf(value);
    }

    /** Counts code points, so emoji take one column. */
    private static int width(String s) {
        return s.codePointCount(0, s.length());
    }

    private static String rule(int[] widths) {
        StringBuilder out = new StringBuilder("+");
        for (int w : widths) {
            out.append("-".repeat(w + 2)).append('+');
        }
        return out.toString();
    }

    private static String line(String[] values, int[] widths, QueryResult result, boolean header) {
        StringBuilder out = new StringBuilder("|");
        for (int c = 0; c < values.length; c++) {
            DataType type = result.schema().type(c);
            boolean right = !header && type != DataType.VARCHAR && type != DataType.BOOLEAN;
            String pad = " ".repeat(widths[c] - width(values[c]));
            out.append(' ').append(right ? pad + values[c] : values[c] + pad).append(" |");
        }
        return out.toString();
    }
}
