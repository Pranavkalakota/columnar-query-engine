package columnar.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.tpch.TpchPlans;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SelectParserTest {

    private static final List<String> TPCH = List.of(TpchPlans.Q1_SQL, TpchPlans.Q3_SQL, TpchPlans.Q3_GROUPED_SQL,
            TpchPlans.Q6_SQL, TpchPlans.Q12_SQL, TpchPlans.Q14_SQL);

    private static String all(List<Ast.Node> nodes) {
        return nodes.stream().map(SqlPrinter::print).collect(Collectors.joining(", "));
    }

    @Test
    @DisplayName("TPC-H Q3 parses into three comma-joined tables, grouped, ordered and limited")
    void q3() {
        Ast.Select q3 = Parser.parse(TpchPlans.Q3_SQL);
        assertEquals("customer", q3.from().name());
        assertEquals(List.of("orders", "lineitem"), q3.joins().stream().map(j -> j.table().name()).toList());
        assertTrue(q3.joins().stream().allMatch(j -> j.on() == null), "comma joins carry no ON");
        assertEquals("l_orderkey, o_orderdate, o_shippriority", all(q3.groupBy()));
        assertEquals("revenue", q3.items().get(3).alias());
        assertEquals(List.of(true, false), q3.orderBy().stream().map(Ast.OrderItem::descending).toList());
        assertEquals(10L, q3.limit());
        for (String sql : TPCH) {
            Parser.parse(sql);
        }
    }

    @Test
    @DisplayName("every clause at once")
    void everyClause() {
        Ast.Select s = Parser.parse("""
                explain SELECT DISTINCT a AS x, b y, t.*, *
                FROM t1 AS a JOIN t2 b ON a.k = b.k INNER JOIN t3 ON x = y, t4
                WHERE p GROUP BY a, b HAVING count(*) > 1
                ORDER BY 1 DESC NULLS FIRST, b ASC NULLS LAST, c LIMIT 5;""");
        assertTrue(s.explain() && s.distinct());
        assertEquals("a, b, t.*, *", all(s.items().stream().map(Ast.SelectItem::expr).toList()));
        assertEquals(List.of("x", "y"), List.of(s.items().get(0).alias(), s.items().get(1).alias()));
        assertNull(s.items().get(2).alias());
        assertEquals("t1 a", s.from().name() + " " + s.from().alias());
        assertEquals("t2 b (a.k = b.k), t3 null (x = y), t4 null null", s.joins().stream()
                .map(j -> j.table().name() + " " + j.table().alias() + " "
                        + (j.on() == null ? "null" : SqlPrinter.print(j.on())))
                .collect(Collectors.joining(", ")));
        assertEquals("p", SqlPrinter.print(s.where()));
        assertEquals("(COUNT(*) > 1)", SqlPrinter.print(s.having()));
        assertEquals("1 true true, b false false, c false null", s.orderBy().stream()
                .map(o -> SqlPrinter.print(o.expr()) + " " + o.descending() + " " + o.nullsFirst())
                .collect(Collectors.joining(", ")));
        assertEquals(5L, s.limit());
        Ast.Select outer = Parser.parse("SELECT 1 FROM a LEFT JOIN b ON x = y LEFT OUTER JOIN c ON z = w JOIN d ON v = u");
        assertEquals(List.of(true, true, false), outer.joins().stream().map(Ast.Join::left).toList());
        Ast.Select bare = Parser.parse("SELECT 1 FROM t");
        assertNull(bare.where());
        assertNull(bare.limit());
        assertTrue(bare.joins().isEmpty() && bare.groupBy().isEmpty() && bare.orderBy().isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT a|1|9|expected FROM, found end of input",
        "SELECT FROM t|1|8|expected an expression, found 'FROM'",
        "SELECT a FROM|1|14|expected a table name, found end of input",
        "SELECT a FROM 't'|1|15|expected a table name, found 't'",
        "SELECT a b c FROM t|1|12|expected FROM, found 'c'",
        "SELECT a FROM t LIMIT 1.5|1|23|expected a row count, found '1.5'",
        "SELECT a FROM t ORDER a|1|23|expected BY, found 'a'",
        "SELECT a FROM t JOIN u WHERE p|1|24|expected ON, found 'WHERE'",
        "SELECT a FROM t;;|1|17|expected end of query, found ';'",
        "SELECT a FROM t ORDER BY a NULLS|1|33|expected LAST, found end of input",
        "SELECT a,\\n  b\\nFROM t WHERE)|3|13|expected an expression, found ')'",
        "FROM t|1|1|expected SELECT, found 'FROM'",
        "|1|1|expected SELECT, found end of input",
    })
    @DisplayName("statement errors name what was expected and where")
    void errors(String sql, int line, int column, String message) {
        String text = sql == null ? "" : sql.replace("\\n", "\n");
        SqlException e = assertThrows(SqlException.class, () -> Parser.parse(text));
        assertEquals("line " + line + ", column " + column + ": " + message, e.getMessage());
    }

    private static void parsesOrRefuses(String sql) {
        try {
            Parser.parse(sql);
        } catch (SqlException expected) {
            // the one exception the parser may throw
        }
    }

    @Test
    @DisplayName("random token soup never hangs and throws only SqlException")
    void tokenSoup() {
        String[] vocabulary = ("SELECT FROM WHERE GROUP BY HAVING ORDER LIMIT AS JOIN ON AND OR NOT IS NULL BETWEEN IN"
                + " LIKE CASE WHEN THEN ELSE END CAST DATE DISTINCT ASC DESC NULLS FIRST a b t 1 2.5 'x' \"q\""
                + " , . ( ) ; * + - / = <> < <= > >= count").split(" ");
        Random random = new Random(20261211L);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (int i = 0; i < 30_000; i++) {
                StringBuilder sql = new StringBuilder(random.nextBoolean() ? "SELECT " : "");
                int length = random.nextInt(25);
                for (int j = 0; j < length; j++) {
                    sql.append(vocabulary[random.nextInt(vocabulary.length)]).append(' ');
                }
                parsesOrRefuses(sql.toString());
            }
        });
    }

    @Test
    @DisplayName("mutated TPC-H queries never hang and throw only SqlException")
    void mutatedQueries() {
        Random random = new Random(20261212L);
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (String sql : TPCH) {
                List<Token> original = Lexer.tokenize(sql);
                for (int i = 0; i < 3_000; i++) {
                    List<Token> tokens = new ArrayList<>(original.subList(0, original.size() - 1));
                    for (int edits = 1 + random.nextInt(3); edits > 0 && !tokens.isEmpty(); edits--) {
                        int at = random.nextInt(tokens.size());
                        switch (random.nextInt(3)) {
                            case 0 -> tokens.remove(at);
                            case 1 -> tokens.add(at, tokens.get(random.nextInt(tokens.size())));
                            default -> tokens.set(at, tokens.get(random.nextInt(tokens.size())));
                        }
                    }
                    parsesOrRefuses(tokens.stream().map(SelectParserTest::text).collect(Collectors.joining(" ")));
                }
            }
        });
    }

    private static String text(Token token) {
        return switch (token.type()) {
            case STRING -> "'" + token.text().replace("'", "''") + "'";
            case QUOTED_IDENTIFIER -> "\"" + token.text().replace("\"", "\"\"") + "\"";
            default -> token.text();
        };
    }
}
