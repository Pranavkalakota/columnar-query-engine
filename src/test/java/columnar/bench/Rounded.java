package columnar.bench;

import java.util.ArrayList;
import java.util.List;

/** Rows as text, doubles to 9 digits, for comparing engines. */
final class Rounded {

    private Rounded() {
    }

    /** Summation order moves only the last bits of a double. */
    static List<String> rows(List<List<Object>> rows) {
        List<String> out = new ArrayList<>(rows.size());
        for (List<Object> row : rows) {
            StringBuilder line = new StringBuilder();
            for (Object v : row) {
                line.append(v instanceof Double d ? String.format("%.9g", d) : String.valueOf(v)).append('|');
            }
            out.add(line.toString());
        }
        return out;
    }
}
