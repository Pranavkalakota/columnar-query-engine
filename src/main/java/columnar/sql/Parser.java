package columnar.sql;

import columnar.expr.BinaryOp;
import columnar.sql.Ast.LiteralKind;
import columnar.sql.Ast.Node;
import columnar.sql.Ast.Pos;
import java.util.List;
import java.util.Map;

/** Recursive descent over the PRD's SELECT grammar. */
public final class Parser {

    private static final Map<TokenType, BinaryOp> COMPARISONS = Map.of(
            TokenType.EQUAL, BinaryOp.EQUAL, TokenType.NOT_EQUAL, BinaryOp.NOT_EQUAL,
            TokenType.LESS, BinaryOp.LESS, TokenType.LESS_OR_EQUAL, BinaryOp.LESS_OR_EQUAL,
            TokenType.GREATER, BinaryOp.GREATER, TokenType.GREATER_OR_EQUAL, BinaryOp.GREATER_OR_EQUAL);

    private final List<Token> tokens;
    private int at;

    private Parser(List<Token> tokens) {
        this.tokens = tokens;
    }
    /** Parses one expression and nothing after it. */
    public static Node parseExpression(String sql) {
        Parser parser = new Parser(Lexer.tokenize(sql));
        Node node = parser.expr();
        parser.expect(TokenType.EOF, "end of expression");
        return node;
    }
    /** An optional alias, with or without AS. */
    Node expr() {
        Node left = and();
        while (peekKeyword("OR")) {
            Pos pos = Pos.of(next());
            left = new Ast.Binary(BinaryOp.OR, left, and(), pos);
        }
        return left;
    }

    private Node and() {
        Node left = not();
        while (peekKeyword("AND")) {
            Pos pos = Pos.of(next());
            left = new Ast.Binary(BinaryOp.AND, left, not(), pos);
        }
        return left;
    }

    private Node not() {
        if (peekKeyword("NOT")) {
            Pos pos = Pos.of(next());
            return new Ast.Not(not(), pos);
        }
        return predicate();
    }

    /** At most one comparison; comparisons do not chain. */
    private Node predicate() {
        Node left = additive();
        BinaryOp op = COMPARISONS.get(peek().type());
        if (op != null) {
            Pos pos = Pos.of(next());
            return new Ast.Binary(op, left, additive(), pos);
        }
        return left;
    }

    private Node additive() {
        Node left = multiplicative();
        while (peek().type() == TokenType.PLUS || peek().type() == TokenType.MINUS) {
            Token op = next();
            BinaryOp binary = op.type() == TokenType.PLUS ? BinaryOp.ADD : BinaryOp.SUBTRACT;
            left = new Ast.Binary(binary, left, multiplicative(), Pos.of(op));
        }
        return left;
    }

    private Node multiplicative() {
        Node left = unary();
        while (peek().type() == TokenType.STAR || peek().type() == TokenType.SLASH) {
            Token op = next();
            BinaryOp binary = op.type() == TokenType.STAR ? BinaryOp.MULTIPLY : BinaryOp.DIVIDE;
            left = new Ast.Binary(binary, left, unary(), Pos.of(op));
        }
        return left;
    }

    private Node unary() {
        if (peek().type() == TokenType.MINUS) {
            Pos pos = Pos.of(next());
            return new Ast.Negate(unary(), pos);
        }
        if (accept(TokenType.PLUS)) {
            return unary();
        }
        return primary();
    }

    private Node primary() {
        Token token = next();
        Pos pos = Pos.of(token);
        switch (token.type()) {
            case INTEGER:
                return new Ast.Literal(LiteralKind.INTEGER, integer(token), pos);
            case DECIMAL:
                return new Ast.Literal(LiteralKind.DECIMAL, Double.parseDouble(token.text()), pos);
            case STRING:
                return new Ast.Literal(LiteralKind.STRING, token.text(), pos);
            case LEFT_PAREN:
                Node inner = expr();
                expect(TokenType.RIGHT_PAREN, "')'");
                return inner;
            case IDENTIFIER, QUOTED_IDENTIFIER:
                return name(token);
            default:
                throw error(token, "an expression");
        }
    }

    /** A column, {@code t.c} or {@code t.*}. */
    private Node name(Token first) {
        Pos pos = Pos.of(first);
        if (!accept(TokenType.DOT)) {
            return new Ast.Column(null, first.text(), pos);
        }
        if (accept(TokenType.STAR)) {
            return new Ast.Star(first.text(), pos);
        }
        return new Ast.Column(first.text(), identifier("a column name"), pos);
    }
    private static long integer(Token token) {
        try {
            return Long.parseLong(token.text());
        } catch (NumberFormatException e) {
            throw new SqlException("integer out of range: " + token.text(), token.line(), token.column());
        }
    }

    private String identifier(String what) {
        Token token = next();
        if (token.type() != TokenType.IDENTIFIER && token.type() != TokenType.QUOTED_IDENTIFIER) {
            throw error(token, what);
        }
        return token.text();
    }

    private Token peek() {
        return tokens.get(at);
    }

    /** Never moves past EOF. */
    private Token next() {
        Token token = tokens.get(at);
        if (token.type() != TokenType.EOF) {
            at++;
        }
        return token;
    }

    private boolean accept(TokenType type) {
        if (peek().type() == type) {
            next();
            return true;
        }
        return false;
    }

    private boolean peekKeyword(String keyword) {
        return peek().isKeyword(keyword);
    }

    private boolean acceptKeyword(String keyword) {
        if (peekKeyword(keyword)) {
            next();
            return true;
        }
        return false;
    }

    private Token expect(TokenType type, String what) {
        if (peek().type() != type) {
            throw error(peek(), what);
        }
        return next();
    }

    private void expectKeyword(String keyword) {
        if (!acceptKeyword(keyword)) {
            throw error(peek(), keyword);
        }
    }

    private static SqlException error(Token found, String expected) {
        return new SqlException("expected " + expected + ", found " + found, found.line(), found.column());
    }
}
