package columnar.differential;

import java.time.LocalDate;
import java.util.List;
import java.util.Random;

/** Random well-typed expressions over a list of columns. */
final class ExprGenerator {

    enum Kind { INT, DOUBLE, STRING, DATE, BOOL }

    record Col(String name, Kind kind) {
    }

    private static final String[] STRINGS = {"", "a", "ab", "Z", "é", "😀", "BUILDING", "x y", "it's"};
    /** DECIMAL literals; some are inexact in binary, like 1.1. */
    private static final String[] EXACT = {"0.5", "0.25", "1.5", "2.5", "12.75", "50.0", "1.1", "0.07", "3.33"};
    private static final String[] OPS = {"=", "<>", "<", "<=", ">", ">="};
    static final Kind[] VALUES = {Kind.INT, Kind.DOUBLE, Kind.STRING, Kind.DATE};

    private final Random random;
    private final List<Col> cols;

    ExprGenerator(Random random, List<Col> cols) {
        this.random = random;
        this.cols = cols;
    }

    String expr(Kind kind, int depth) {
        if (kind == Kind.BOOL) {
            return bool(depth);
        }
        if (depth <= 0 || random.nextInt(3) == 0) {
            return leaf(kind);
        }
        int d = depth - 1;
        return switch (kind) {
            case INT -> switch (random.nextInt(5)) {
                case 0 -> "(" + expr(Kind.INT, d) + " + " + expr(Kind.INT, d) + ")";
                case 1 -> "(" + expr(Kind.INT, d) + " - " + expr(Kind.INT, d) + ")";
                case 2 -> "(" + expr(Kind.INT, d) + " * " + (1 + random.nextInt(9)) + ")";
                case 3 -> "-(" + expr(Kind.INT, d) + ")";
                default -> caseOf(Kind.INT, d);
            };
            case DOUBLE -> switch (random.nextInt(5)) {
                case 0 -> "(" + expr(Kind.DOUBLE, d) + " + " + expr(numeric(), d) + ")";
                case 1 -> "(" + expr(numeric(), d) + " - " + expr(Kind.DOUBLE, d) + ")";
                case 2 -> "(" + expr(Kind.DOUBLE, d) + " * " + EXACT[random.nextInt(EXACT.length)] + ")";
                case 3 -> "(" + expr(numeric(), d) + " / " + (random.nextBoolean() ? "4" : "0.5") + ")";
                default -> caseOf(Kind.DOUBLE, d);
            };
            default -> caseOf(kind, d);
        };
    }

    private String caseOf(Kind kind, int depth) {
        StringBuilder sql = new StringBuilder("CASE");
        for (int i = 0, n = 1 + random.nextInt(2); i < n; i++) {
            sql.append(" WHEN ").append(bool(depth)).append(" THEN ").append(expr(kind, depth));
        }
        if (random.nextBoolean()) {
            sql.append(" ELSE ").append(expr(kind, depth));
        }
        return sql.append(" END").toString();
    }

    String bool(int depth) {
        Kind kind = VALUES[random.nextInt(4)];
        int d = Math.max(0, depth - 1);
        String not = random.nextBoolean() ? " NOT" : "";
        return switch (random.nextInt(depth <= 0 ? 6 : 9)) {
            case 0 -> operand(kind, d) + " " + op() + " " + expr(kind == Kind.DOUBLE ? numeric() : kind, d);
            case 1 -> operand(kind, d) + " IS" + not + " NULL";
            case 2 -> operand(kind, d) + not + " BETWEEN " + leaf(kind) + " AND " + leaf(kind);
            case 3 -> operand(kind, d) + not + " IN (" + leaf(kind) + ", " + leaf(kind)
                    + (random.nextInt(4) == 0 ? ", NULL" : "") + ")";
            case 4 -> operand(Kind.STRING, d) + not + " LIKE " + pattern();
            case 5 -> column(kind) + " " + op() + " " + (random.nextInt(8) == 0 ? "NULL" : leaf(kind));
            case 6 -> "(" + bool(d) + " AND " + bool(d) + ")";
            case 7 -> "(" + bool(d) + " OR " + bool(d) + ")";
            default -> "NOT (" + bool(d) + ")";
        };
    }

    /** Mostly a bare column, so predicates are rarely constant. */
    private String operand(Kind kind, int depth) {
        return depth == 0 || random.nextInt(3) > 0 ? column(kind) : expr(kind, depth);
    }

    String leaf(Kind kind) {
        if (random.nextBoolean()) {
            return column(kind);
        }
        return switch (kind) {
            case INT -> Integer.toString(random.nextInt(4) == 0 ? random.nextInt(5000) : random.nextInt(60) - 5);
            case DOUBLE -> random.nextBoolean() ? EXACT[random.nextInt(EXACT.length)]
                    : random.nextInt(10_000) / 100 + ".0";
            case STRING -> quote(STRINGS[random.nextInt(STRINGS.length)]);
            case DATE -> "DATE '" + LocalDate.ofEpochDay(8990 + random.nextInt(520)) + "'";
            case BOOL -> bool(0);
        };
    }

    String column(Kind kind) {
        List<Col> matching = cols.stream().filter(c -> c.kind() == kind).toList();
        return matching.get(random.nextInt(matching.size())).name();
    }

    private String pattern() {
        StringBuilder out = new StringBuilder();
        String base = STRINGS[random.nextInt(STRINGS.length)];
        base.codePoints().forEach(c -> out.append(random.nextInt(4) == 0 ? "_" : Character.toString(c)));
        if (random.nextBoolean()) {
            out.insert(random.nextInt(out.length() + 1), '%');
        }
        return quote(out.toString());
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    String op() {
        return OPS[random.nextInt(OPS.length)];
    }

    Kind numeric() {
        return random.nextBoolean() ? Kind.INT : Kind.DOUBLE;
    }

    Kind any() {
        return Kind.values()[random.nextInt(Kind.values().length)];
    }
}
