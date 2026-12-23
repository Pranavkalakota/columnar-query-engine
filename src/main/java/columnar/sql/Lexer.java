package columnar.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Turns SQL text into tokens, tracking line and column. */
public final class Lexer {

    static final Set<String> KEYWORDS = Set.of(
            "SELECT", "DISTINCT", "FROM", "WHERE", "GROUP", "BY", "HAVING", "ORDER", "ASC", "DESC",
            "NULLS", "FIRST", "LAST", "LIMIT", "AS", "JOIN", "INNER", "ON", "AND", "OR", "NOT", "IS",
            "NULL", "BETWEEN", "IN", "LIKE", "CASE", "WHEN", "THEN", "ELSE", "END", "CAST", "DATE",
            "TRUE", "FALSE", "EXPLAIN", "LEFT", "OUTER");

    private static final Map<String, TokenType> SYMBOLS = Map.ofEntries(
            Map.entry(",", TokenType.COMMA), Map.entry(".", TokenType.DOT), Map.entry(";", TokenType.SEMICOLON),
            Map.entry("(", TokenType.LEFT_PAREN), Map.entry(")", TokenType.RIGHT_PAREN),
            Map.entry("*", TokenType.STAR), Map.entry("+", TokenType.PLUS), Map.entry("-", TokenType.MINUS),
            Map.entry("/", TokenType.SLASH), Map.entry("=", TokenType.EQUAL), Map.entry("<", TokenType.LESS),
            Map.entry(">", TokenType.GREATER), Map.entry("<=", TokenType.LESS_OR_EQUAL),
            Map.entry(">=", TokenType.GREATER_OR_EQUAL), Map.entry("<>", TokenType.NOT_EQUAL),
            Map.entry("!=", TokenType.NOT_EQUAL));

    private final String sql;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;
    private int line = 1;
    private int column = 1;

    private Lexer(String sql) {
        this.sql = sql;
    }

    public static List<Token> tokenize(String sql) {
        Lexer lexer = new Lexer(sql);
        lexer.run();
        return List.copyOf(lexer.tokens);
    }

    private void run() {
        while (true) {
            skipSpaceAndComments();
            if (pos >= sql.length()) {
                tokens.add(new Token(TokenType.EOF, "", line, column));
                return;
            }
            int startLine = line;
            int startColumn = column;
            int c = sql.codePointAt(pos);
            if (Character.isLetter(c) || c == '_') {
                word(startLine, startColumn);
            } else if (isDigit(c) || (c == '.' && pos + 1 < sql.length() && isDigit(sql.charAt(pos + 1)))) {
                number(startLine, startColumn);
            } else if (c == '\'') {
                quoted('\'', TokenType.STRING, startLine, startColumn);
            } else if (c == '"') {
                quoted('"', TokenType.QUOTED_IDENTIFIER, startLine, startColumn);
            } else {
                symbol(c, startLine, startColumn);
            }
        }
    }

    private void skipSpaceAndComments() {
        while (pos < sql.length()) {
            char c = sql.charAt(pos);
            if (Character.isWhitespace(c)) {
                advance();
            } else if (sql.startsWith("--", pos)) {
                while (pos < sql.length() && sql.charAt(pos) != '\n') {
                    advance();
                }
            } else if (sql.startsWith("/*", pos)) {
                int startLine = line;
                int startColumn = column;
                advance();
                advance();
                while (!sql.startsWith("*/", pos)) {
                    if (pos >= sql.length()) {
                        throw new SqlException("unterminated comment", startLine, startColumn);
                    }
                    advance();
                }
                advance();
                advance();
            } else {
                return;
            }
        }
    }

    /** Moves past one code point, counting lines. */
    private void advance() {
        int c = sql.codePointAt(pos);
        pos += Character.charCount(c);
        if (c == '\n') {
            line++;
            column = 1;
        } else {
            column++;
        }
    }

    private void word(int startLine, int startColumn) {
        int start = pos;
        while (pos < sql.length() && (Character.isLetterOrDigit(sql.codePointAt(pos)) || sql.charAt(pos) == '_')) {
            advance();
        }
        String text = sql.substring(start, pos);
        String upper = text.toUpperCase(Locale.ROOT);
        tokens.add(KEYWORDS.contains(upper)
                ? new Token(TokenType.KEYWORD, upper, startLine, startColumn)
                : new Token(TokenType.IDENTIFIER, text, startLine, startColumn));
    }

    /** Digits, an optional fraction, an optional exponent. */
    private void number(int startLine, int startColumn) {
        int start = pos;
        boolean decimal = false;
        digits();
        if (pos < sql.length() && sql.charAt(pos) == '.') {
            decimal = true;
            advance();
            digits();
        }
        if (pos < sql.length() && (sql.charAt(pos) == 'e' || sql.charAt(pos) == 'E')) {
            decimal = true;
            advance();
            if (pos < sql.length() && (sql.charAt(pos) == '+' || sql.charAt(pos) == '-')) {
                advance();
            }
            if (pos >= sql.length() || !isDigit(sql.charAt(pos))) {
                throw new SqlException("malformed number: exponent needs digits", startLine, startColumn);
            }
            digits();
        }
        if (pos < sql.length() && (Character.isLetter(sql.codePointAt(pos)) || sql.charAt(pos) == '_')) {
            throw new SqlException("malformed number: letters follow digits", startLine, startColumn);
        }
        tokens.add(new Token(decimal ? TokenType.DECIMAL : TokenType.INTEGER, sql.substring(start, pos),
                startLine, startColumn));
    }

    private void digits() {
        while (pos < sql.length() && isDigit(sql.charAt(pos))) {
            advance();
        }
    }

    private static boolean isDigit(int c) {
        return c >= '0' && c <= '9';
    }

    /** A doubled quote stands for one quote. */
    private void quoted(char quote, TokenType type, int startLine, int startColumn) {
        StringBuilder text = new StringBuilder();
        advance();
        while (true) {
            if (pos >= sql.length()) {
                String what = type == TokenType.STRING ? "string" : "quoted identifier";
                throw new SqlException("unterminated " + what, startLine, startColumn);
            }
            int c = sql.codePointAt(pos);
            advance();
            if (c == quote) {
                if (pos < sql.length() && sql.charAt(pos) == quote) {
                    advance();
                } else {
                    break;
                }
            }
            text.appendCodePoint(c);
        }
        if (type == TokenType.QUOTED_IDENTIFIER && text.isEmpty()) {
            throw new SqlException("empty quoted identifier", startLine, startColumn);
        }
        tokens.add(new Token(type, text.toString(), startLine, startColumn));
    }

    /** The longest operator wins, so "<=" is one token. */
    private void symbol(int c, int startLine, int startColumn) {
        for (int width = 2; width >= 1; width--) {
            TokenType type = pos + width <= sql.length() ? SYMBOLS.get(sql.substring(pos, pos + width)) : null;
            if (type != null) {
                tokens.add(new Token(type, sql.substring(pos, pos + width), startLine, startColumn));
                pos += width;
                column += width;
                return;
            }
        }
        throw new SqlException("unexpected character '" + Character.toString(c) + "'", startLine, startColumn);
    }
}
