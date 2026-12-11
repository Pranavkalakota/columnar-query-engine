package columnar.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ExpressionParserTest {

    private static String shape(String sql) {
        return SqlPrinter.print(Parser.parseExpression(sql));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "a OR b AND c|(a OR (b AND c))",
        "a AND b OR c|((a AND b) OR c)",
        "NOT a AND b|((NOT a) AND b)",
        "NOT a = b|(NOT (a = b))",
        "a = b + c * d|(a = (b + (c * d)))",
        "a - b - c|((a - b) - c)",
        "a / b * c|((a / b) * c)",
        "-a * b|((-a) * b)",
        "- -a|(-(-a))",
        "+a|a",
        "(a OR b) AND c|((a OR b) AND c)",
        "a + b < c - d|((a + b) < (c - d))",
        "NOT NOT a|(NOT (NOT a))",
    })
    @DisplayName("operators bind as DuckDB binds them")
    void precedence(String sql, String expected) {
        assertEquals(expected, shape(sql));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "x BETWEEN 1 AND 2 AND y|((x BETWEEN 1 AND 2) AND y)",
        "x NOT BETWEEN a + 1 AND b * 2|(x NOT BETWEEN (a + 1) AND (b * 2))",
        "x BETWEEN 1 AND 2 OR x BETWEEN 5 AND 6|((x BETWEEN 1 AND 2) OR (x BETWEEN 5 AND 6))",
        "x IN (1, 2, 3) AND y NOT IN ('a')|((x IN (1, 2, 3)) AND (y NOT IN ('a')))",
        "x LIKE 'PROMO%' OR x NOT LIKE '%a_'|((x LIKE 'PROMO%') OR (x NOT LIKE '%a_'))",
        "x IS NULL OR y IS NOT NULL|((x IS NULL) OR (y IS NOT NULL))",
        "NOT x IS NULL|(NOT (x IS NULL))",
        "x + 1 IS NULL|((x + 1) IS NULL)",
    })
    @DisplayName("BETWEEN's AND belongs to BETWEEN, and the other predicates")
    void predicates(String sql, String expected) {
        assertEquals(expected, shape(sql));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "CASE WHEN a THEN 1 WHEN b THEN 2 ELSE 3 END|(CASE WHEN a THEN 1 WHEN b THEN 2 ELSE 3 END)",
        "CASE WHEN a = 1 THEN x END + 1|((CASE WHEN (a = 1) THEN x END) + 1)",
        "CAST('1998-09-02' AS DATE)|CAST('1998-09-02' AS DATE)",
        "cast(x + 1 AS bigint)|CAST((x + 1) AS BIGINT)",
        "count(*)|COUNT(*)",
        "Sum(DISTINCT a * b)|SUM(DISTINCT (a * b))",
        "now()|NOW()",
        "t.c + \"Odd Name\"|(t.c + Odd Name)",
        "DATE '1994-01-01'|DATE '1994-01-01'",
        "-9223372036854775808|-9223372036854775808",
        "9223372036854775807|9223372036854775807",
        "1.5e2 + .5|(150.0 + 0.5)",
        "'it''s'|'it's'",
        "TRUE AND NOT FALSE OR NULL|((true AND (NOT false)) OR NULL)",
    })
    @DisplayName("CASE, CAST, calls, qualified names and literals")
    void primaries(String sql, String expected) {
        assertEquals(expected, shape(sql));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "a = b = c|1|7|expected end of expression, found '='",
        "a <|1|4|expected an expression, found end of input",
        "a NOT b|1|7|expected BETWEEN, IN or LIKE after NOT, found 'b'",
        "x BETWEEN 1 OR 2|1|13|expected AND, found 'OR'",
        "x IN 1|1|6|expected '(', found '1'",
        "CASE a WHEN 1 THEN 2 END|1|6|expected WHEN, found 'a'",
        "CASE WHEN a THEN 1|1|19|expected END, found end of input",
        "CAST(x AS 'int')|1|11|expected a type name, found 'int'",
        "DATE '1994-02-30'|1|6|invalid date '1994-02-30', expected YYYY-MM-DD",
        "DATE 5|1|6|expected a date string after DATE, found '5'",
        "9223372036854775808|1|1|integer out of range: 9223372036854775808",
        "f(a,)|1|5|expected an expression, found ')'",
        "t.|1|3|expected a column name, found end of input",
        "(a + b|1|7|expected ')', found end of input",
        "a IS 5|1|6|expected NULL, found '5'",
    })
    @DisplayName("errors name what was expected and where")
    void errors(String sql, int line, int column, String message) {
        SqlException e = assertThrows(SqlException.class, () -> Parser.parseExpression(sql));
        assertEquals("line " + line + ", column " + column + ": " + message, e.getMessage());
    }

    @Test
    @DisplayName("deep nesting is a SqlException, not a stack overflow")
    void depthLimit() {
        assertEquals("((a + 1) + 1)", shape("(".repeat(250) + "a + 1 + 1" + ")".repeat(250)));
        for (String open : new String[] {"(", "- ", "NOT ", "f(", "CASE WHEN "}) {
            SqlException e = assertThrows(SqlException.class, () -> Parser.parseExpression(open.repeat(100_000) + "a"));
            assertEquals("expression nested too deeply", e.getMessage().replaceFirst("^line \\d+, column \\d+: ", ""));
        }
    }
}
