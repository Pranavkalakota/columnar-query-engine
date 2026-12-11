package columnar.sql;

/** One token; keywords are upper-cased, strings unescaped. */
public record Token(TokenType type, String text, int line, int column) {

    public boolean isKeyword(String keyword) {
        return type == TokenType.KEYWORD && text.equals(keyword);
    }

    @Override
    public String toString() {
        return type == TokenType.EOF ? "end of input" : "'" + text + "'";
    }
}
