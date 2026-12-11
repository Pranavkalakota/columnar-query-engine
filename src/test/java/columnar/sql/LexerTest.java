package columnar.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LexerTest {

    private static String kinds(String sql) {
        StringBuilder out = new StringBuilder();
        for (Token t : Lexer.tokenize(sql)) {
            out.append(out.isEmpty() ? "" : " ").append(t.type()).append(t.type() == TokenType.EOF ? "" : ":" + t.text());
        }
        return out.toString();
    }

    @Test
    @DisplayName("keywords match any case and come out upper-cased")
    void keywordsIgnoreCase() {
        assertEquals("KEYWORD:SELECT IDENTIFIER:Price KEYWORD:FROM IDENTIFIER:t EOF", kinds("sElEcT Price from t"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "1|INTEGER:1 EOF",
        "1.5|DECIMAL:1.5 EOF",
        ".5|DECIMAL:.5 EOF",
        "1.|DECIMAL:1. EOF",
        "1e3|DECIMAL:1e3 EOF",
        "2.5E-4|DECIMAL:2.5E-4 EOF",
        "1e+2|DECIMAL:1e+2 EOF",
        "-7|MINUS:- INTEGER:7 EOF",
        "t.c|IDENTIFIER:t DOT:. IDENTIFIER:c EOF",
    })
    @DisplayName("numbers in every form TPC-H and DuckDB accept")
    void numbers(String sql, String expected) {
        assertEquals(expected, kinds(sql));
    }

    @Test
    @DisplayName("a doubled quote inside a string is one quote")
    void stringEscapes() {
        assertEquals("STRING:it's STRING: STRING:'' EOF", kinds("'it''s' '' ''''''"));
        assertEquals("STRING:a\nb😀 EOF", kinds("'a\nb😀'"));
    }

    @Test
    @DisplayName("quoted identifiers keep case, spaces and keywords")
    void quotedIdentifiers() {
        assertEquals("QUOTED_IDENTIFIER:Select me QUOTED_IDENTIFIER:a\"b EOF", kinds("\"Select me\" \"a\"\"b\""));
    }

    @Test
    @DisplayName("both comment styles are skipped")
    void comments() {
        assertEquals("INTEGER:1 INTEGER:2 INTEGER:3 EOF", kinds("1 -- one\n2 /* two\n lines */ 3 -- end"));
        assertEquals("INTEGER:1 SLASH:/ INTEGER:2 EOF", kinds("1/2"));
    }

    @Test
    @DisplayName("every operator, the two-character ones first")
    void operators() {
        assertEquals("LESS_OR_EQUAL:<= GREATER_OR_EQUAL:>= NOT_EQUAL:<> NOT_EQUAL:!= LESS:< GREATER:> EQUAL:="
                + " STAR:* PLUS:+ COMMA:, LEFT_PAREN:( RIGHT_PAREN:) SEMICOLON:; EOF", kinds("<= >= <> != < > = * + , ( ) ;"));
    }

    @Test
    @DisplayName("tokens carry the line and column they start at")
    void positions() {
        List<Token> tokens = Lexer.tokenize("SELECT a,\n  'x'\n\t'😀'b");
        int[][] expected = {{1, 1}, {1, 8}, {1, 9}, {2, 3}, {3, 2}, {3, 5}};
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i][0], tokens.get(i).line(), tokens.get(i) + " line");
            assertEquals(expected[i][1], tokens.get(i).column(), tokens.get(i) + " column");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "SELECT 'abc|1|8|unterminated string",
        "\"ab|1|1|unterminated quoted identifier",
        "\"\"|1|1|empty quoted identifier",
        "1 /* never\\nends|1|3|unterminated comment",
        "x\\n  1e|2|3|malformed number: exponent needs digits",
        "12abc|1|1|malformed number: letters follow digits",
        "a ? b|1|3|unexpected character '?'",
        "a ! b|1|3|unexpected character '!'",
    })
    @DisplayName("errors say what went wrong and where")
    void errors(String sql, int line, int column, String message) {
        SqlException e = assertThrows(SqlException.class, () -> Lexer.tokenize(sql.replace("\\n", "\n")));
        assertEquals(line, e.line());
        assertEquals(column, e.column());
        assertEquals("line " + line + ", column " + column + ": " + message, e.getMessage());
    }

    @Test
    @DisplayName("random text either lexes or throws SqlException, never anything else")
    void fuzz() {
        String alphabet = "aZ_09.e+-*/'\"\n -<>=!;(),😀é?";
        Random random = new Random(20261211L);
        for (int i = 0; i < 20_000; i++) {
            StringBuilder sql = new StringBuilder();
            int length = random.nextInt(30);
            for (int j = 0; j < length; j++) {
                sql.appendCodePoint(alphabet.codePointAt(alphabet.offsetByCodePoints(0,
                        random.nextInt(alphabet.codePointCount(0, alphabet.length())))));
            }
            try {
                List<Token> tokens = Lexer.tokenize(sql.toString());
                assertEquals(TokenType.EOF, tokens.get(tokens.size() - 1).type(), sql::toString);
            } catch (SqlException expected) {
                // the one exception the lexer may throw
            }
        }
    }
}
