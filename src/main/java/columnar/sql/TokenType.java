package columnar.sql;

/** What a token is; keywords share one type. */
public enum TokenType {
    KEYWORD, IDENTIFIER, QUOTED_IDENTIFIER, INTEGER, DECIMAL, STRING,
    COMMA, DOT, LEFT_PAREN, RIGHT_PAREN, SEMICOLON,
    STAR, PLUS, MINUS, SLASH,
    EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL,
    EOF
}
