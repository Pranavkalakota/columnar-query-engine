package columnar.differential;

import columnar.differential.ExprGenerator.Col;
import columnar.differential.ExprGenerator.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Random well-typed SQL over SqlOracleTest's tables t and u. */
final class SqlGenerator {

    private static final List<Col> T = List.of(new Col("t_id", Kind.INT), new Col("t_k", Kind.INT),
            new Col("t_g", Kind.STRING), new Col("t_d", Kind.DATE), new Col("t_v", Kind.DOUBLE),
            new Col("t_n", Kind.INT));
    private static final List<Col> U = List.of(new Col("u_id", Kind.INT), new Col("u_n", Kind.INT),
            new Col("u_s", Kind.STRING), new Col("u_w", Kind.DOUBLE));
    private static final Kind[] KEYS = {Kind.INT, Kind.STRING, Kind.DATE, Kind.BOOL};

    private final Random random;
    private ExprGenerator e;
    private boolean ordered;

    SqlGenerator(long seed) {
        random = new Random(seed);
    }

    /** True when the last query's row order is defined. */
    boolean ordered() {
        return ordered;
    }

    String query() {
        boolean join = random.nextInt(4) == 0;
        List<Col> cols = new ArrayList<>(T);
        String from = "t";
        if (join) {
            cols.addAll(U);
            from = random.nextBoolean() ? "t JOIN u ON t_n = u_n" : "u JOIN t ON u_n = t_n AND u_s = t_g";
        }
        e = new ExprGenerator(random, cols);
        String where = random.nextInt(5) == 0 ? "" : " WHERE " + e.bool(random.nextInt(3));
        ordered = false;
        return switch (random.nextInt(5)) {
            case 0 -> grouped(from, where);
            case 1 -> "SELECT " + items(1 + random.nextInt(3)) + " FROM " + from + where;
            case 2 -> "SELECT DISTINCT " + keys(1 + random.nextInt(3)) + " FROM " + from + where;
            default -> plain(from, where, join);
        };
    }

    private String plain(String from, String where, boolean join) {
        List<String> items = new ArrayList<>();
        for (int i = 0, n = 1 + random.nextInt(4); i < n; i++) {
            items.add(e.expr(e.any(), 1 + random.nextInt(3)) + " AS c" + i);
        }
        String sql = "SELECT " + String.join(", ", items) + " FROM " + from + where;
        if (random.nextBoolean()) {
            ordered = true;
            Kind kind = ExprGenerator.VALUES[random.nextInt(4)];
            String first = random.nextBoolean() ? "c0" : "(" + e.column(kind) + " " + e.op() + " " + e.leaf(kind)
                    + ")";
            sql += " ORDER BY " + first + direction() + ", t_id" + direction() + (join ? ", u_id" : "")
                    + " LIMIT " + (1 + random.nextInt(200));
        }
        return sql;
    }

    private String grouped(String from, String where) {
        int keyCount = 1 + random.nextInt(2);
        String sql = "SELECT " + keys(keyCount) + ", " + items(1 + random.nextInt(3))
                + " FROM " + from + where + " GROUP BY 1" + (keyCount == 2 ? ", 2" : "");
        if (random.nextInt(3) == 0) {
            String numeric = random.nextBoolean() ? "count(*)" : "sum(" + e.expr(Kind.INT, 1) + ")";
            sql += " HAVING " + numeric + " " + e.op() + " " + random.nextInt(60);
        }
        return sql;
    }

    private String keys(int n) {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Kind kind = KEYS[random.nextInt(KEYS.length)];
            keys.add((random.nextBoolean() && kind != Kind.BOOL ? e.column(kind) : e.expr(kind, 2)) + " AS k" + i);
        }
        return String.join(", ", keys);
    }

    private String items(int n) {
        List<String> items = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            items.add(aggregate() + " AS a" + i);
        }
        return String.join(", ", items);
    }

    private String aggregate() {
        Kind numeric = random.nextBoolean() ? Kind.INT : Kind.DOUBLE;
        return switch (random.nextInt(6)) {
            case 0 -> "count(*)";
            case 1 -> "count(" + e.expr(e.any(), 2) + ")";
            case 2 -> "sum(" + e.expr(numeric, 2) + ")";
            case 3 -> "avg(" + e.expr(numeric, 2) + ")";
            case 4 -> "min(" + e.expr(ExprGenerator.VALUES[random.nextInt(4)], 2) + ")";
            default -> "max(" + e.expr(ExprGenerator.VALUES[random.nextInt(4)], 2) + ")";
        };
    }

    private String direction() {
        return random.nextBoolean() ? "" : random.nextBoolean() ? " DESC" : " DESC NULLS FIRST";
    }
}
