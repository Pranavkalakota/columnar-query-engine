package columnar.sql;

import columnar.expr.BinaryOp;
import columnar.sql.Ast.LiteralKind;
import columnar.sql.Ast.Node;
import columnar.sql.Ast.Pos;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Recursive descent over the PRD's SELECT grammar. */
public final class Parser {

    private static final Map<TokenType, BinaryOp> COMPARISONS = Map.of(
            TokenType.EQUAL, BinaryOp.EQUAL, TokenType.NOT_EQUAL, BinaryOp.NOT_EQUAL,
            TokenType.LESS, BinaryOp.LESS, TokenType.LESS_OR_EQUAL, BinaryOp.LESS_OR_EQUAL,
            TokenType.GREATER, BinaryOp.GREATER, TokenType.GREATER_OR_EQUAL, BinaryOp.GREATER_OR_EQUAL);

    /** Deep enough for real queries, shallow enough for the stack. */
    private static final int MAX_DEPTH = 512;

    private final List<Token> tokens;
    private int at;
    private int depth;

    private Parser(List<Token> tokens) {
        this.tokens = tokens;
    }

    public static Ast.Select parse(String sql) {
        Parser parser = new Parser(Lexer.tokenize(sql));
        Ast.Select select = parser.statement();
        parser.accept(TokenType.SEMICOLON);
        parser.expect(TokenType.EOF, "end of query");
        return select;
    }

    /** Parses one expression and nothing after it. */
    public static Node parseExpression(String sql) {
        Parser parser = new Parser(Lexer.tokenize(sql));
        Node node = parser.expr();
        parser.expect(TokenType.EOF, "end of expression");
        return node;
    }

    private Ast.Select statement() {
        boolean explain = acceptKeyword("EXPLAIN");
        expectKeyword("SELECT");
        boolean distinct = acceptKeyword("DISTINCT");
        List<Ast.SelectItem> items = new ArrayList<>();
        do {
            items.add(selectItem());
        } while (accept(TokenType.COMMA));
        expectKeyword("FROM");
        Ast.TableRef from = tableRef();
        List<Ast.Join> joins = new ArrayList<>();
        while (true) {
            if (accept(TokenType.COMMA)) {
                joins.add(new Ast.Join(tableRef(), null));
            } else if (peekKeyword("JOIN") || peekKeyword("INNER")) {
                acceptKeyword("INNER");
                expectKeyword("JOIN");
                Ast.TableRef table = tableRef();
                expectKeyword("ON");
                joins.add(new Ast.Join(table, expr()));
            } else if (acceptKeyword("LEFT")) {
                acceptKeyword("OUTER");
                expectKeyword("JOIN");
                Ast.TableRef table = tableRef();
                expectKeyword("ON");
                joins.add(new Ast.Join(table, expr(), true));
            } else {
                break;
            }
        }
        Node where = acceptKeyword("WHERE") ? expr() : null;
        List<Node> groupBy = new ArrayList<>();
        if (acceptKeyword("GROUP")) {
            expectKeyword("BY");
            do {
                groupBy.add(expr());
            } while (accept(TokenType.COMMA));
        }
        Node having = acceptKeyword("HAVING") ? expr() : null;
        List<Ast.OrderItem> orderBy = new ArrayList<>();
        if (acceptKeyword("ORDER")) {
            expectKeyword("BY");
            do {
                orderBy.add(orderItem());
            } while (accept(TokenType.COMMA));
        }
        Long limit = null;
        if (acceptKeyword("LIMIT")) {
            Token count = expect(TokenType.INTEGER, "a row count");
            limit = integer(count);
        }
        return new Ast.Select(explain, distinct, List.copyOf(items), from, List.copyOf(joins), where,
                List.copyOf(groupBy), having, List.copyOf(orderBy), limit);
    }

    private Ast.SelectItem selectItem() {
        if (peek().type() == TokenType.STAR) {
            return new Ast.SelectItem(new Ast.Star(null, Pos.of(next())), null);
        }
        Node expr = expr();
        return new Ast.SelectItem(expr, alias());
    }

    /** An optional alias, with or without AS. */
    private String alias() {
        if (acceptKeyword("AS")) {
            return identifier("an alias");
        }
        TokenType type = peek().type();
        return type == TokenType.IDENTIFIER || type == TokenType.QUOTED_IDENTIFIER ? next().text() : null;
    }

    private Ast.TableRef tableRef() {
        Token name = peek();
        return new Ast.TableRef(identifier("a table name"), alias(), Pos.of(name));
    }

    private Ast.OrderItem orderItem() {
        Node expr = expr();
        boolean descending = acceptKeyword("DESC");
        if (!descending) {
            acceptKeyword("ASC");
        }
        Boolean nullsFirst = null;
        if (acceptKeyword("NULLS")) {
            if (acceptKeyword("FIRST")) {
                nullsFirst = true;
            } else {
                expectKeyword("LAST");
                nullsFirst = false;
            }
        }
        return new Ast.OrderItem(expr, descending, nullsFirst);
    }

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
        descend();
        try {
            if (peekKeyword("NOT")) {
                Pos pos = Pos.of(next());
                return new Ast.Not(not(), pos);
            }
            return predicate();
        } finally {
            depth--;
        }
    }

    private void descend() {
        if (++depth > MAX_DEPTH) {
            Token token = peek();
            throw new SqlException("expression nested too deeply", token.line(), token.column());
        }
    }

    /** One comparison, IS, BETWEEN, IN or LIKE; no chaining. */
    private Node predicate() {
        Node left = additive();
        BinaryOp op = COMPARISONS.get(peek().type());
        if (op != null) {
            Pos pos = Pos.of(next());
            return new Ast.Binary(op, left, additive(), pos);
        }
        if (peekKeyword("IS")) {
            Pos pos = Pos.of(next());
            boolean negated = acceptKeyword("NOT");
            expectKeyword("NULL");
            return new Ast.IsNull(left, negated, pos);
        }
        Pos pos = Pos.of(peek());
        boolean negated = acceptKeyword("NOT");
        if (acceptKeyword("BETWEEN")) {
            Node low = additive();
            expectKeyword("AND");
            return new Ast.Between(left, low, additive(), negated, pos);
        }
        if (acceptKeyword("IN")) {
            expect(TokenType.LEFT_PAREN, "'('");
            List<Node> values = new ArrayList<>();
            do {
                values.add(expr());
            } while (accept(TokenType.COMMA));
            expect(TokenType.RIGHT_PAREN, "')'");
            return new Ast.In(left, List.copyOf(values), negated, pos);
        }
        if (acceptKeyword("LIKE")) {
            return new Ast.Like(left, additive(), negated, pos);
        }
        if (negated) {
            throw error(peek(), "BETWEEN, IN or LIKE after NOT");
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
        descend();
        try {
            if (peek().type() == TokenType.MINUS) {
                Pos pos = Pos.of(next());
                Token digits = peek();
                if (digits.type() == TokenType.INTEGER && digits.text().equals("9223372036854775808")) {
                    next();
                    return new Ast.Literal(LiteralKind.INTEGER, Long.MIN_VALUE, pos);
                }
                return new Ast.Negate(unary(), pos);
            }
            if (accept(TokenType.PLUS)) {
                return unary();
            }
            return primary();
        } finally {
            depth--;
        }
    }

    private Node primary() {
        Token token = next();
        Pos pos = Pos.of(token);
        switch (token.type()) {
            case INTEGER:
                return new Ast.Literal(LiteralKind.INTEGER, integer(token), pos);
            case DECIMAL:
                return new Ast.Literal(LiteralKind.DECIMAL, decimal(token.text()), pos);
            case STRING:
                return new Ast.Literal(LiteralKind.STRING, token.text(), pos);
            case LEFT_PAREN:
                Node inner = expr();
                expect(TokenType.RIGHT_PAREN, "')'");
                return inner;
            case IDENTIFIER, QUOTED_IDENTIFIER:
                return name(token);
            case KEYWORD:
                return keyword(token);
            default:
                throw error(token, "an expression");
        }
    }

    private Node keyword(Token token) {
        Pos pos = Pos.of(token);
        return switch (token.text()) {
            case "NULL" -> new Ast.Literal(LiteralKind.NULL, null, pos);
            case "TRUE", "FALSE" -> new Ast.Literal(LiteralKind.BOOLEAN, token.text().equals("TRUE"), pos);
            case "DATE" -> {
                Token text = expect(TokenType.STRING, "a date string after DATE");
                yield new Ast.Literal(LiteralKind.DATE, date(text), pos);
            }
            case "CASE" -> caseExpr(pos);
            case "CAST" -> {
                expect(TokenType.LEFT_PAREN, "'(' after CAST");
                Node input = expr();
                expectKeyword("AS");
                Token type = next();
                if (type.type() != TokenType.IDENTIFIER && type.type() != TokenType.KEYWORD) {
                    throw error(type, "a type name");
                }
                expect(TokenType.RIGHT_PAREN, "')'");
                yield new Ast.Cast(input, type.text().toUpperCase(Locale.ROOT), pos);
            }
            default -> throw error(token, "an expression");
        };
    }

    private Node caseExpr(Pos pos) {
        List<Ast.When> whens = new ArrayList<>();
        do {
            expectKeyword("WHEN");
            Node condition = expr();
            expectKeyword("THEN");
            whens.add(new Ast.When(condition, expr()));
        } while (peekKeyword("WHEN"));
        Node otherwise = acceptKeyword("ELSE") ? expr() : null;
        expectKeyword("END");
        return new Ast.Case(List.copyOf(whens), otherwise, pos);
    }

    /** A column, {@code t.c}, {@code t.*} or a function call. */
    private Node name(Token first) {
        Pos pos = Pos.of(first);
        if (accept(TokenType.LEFT_PAREN)) {
            return call(first.text().toUpperCase(Locale.ROOT), pos);
        }
        if (!accept(TokenType.DOT)) {
            return new Ast.Column(null, first.text(), pos);
        }
        if (accept(TokenType.STAR)) {
            return new Ast.Star(first.text(), pos);
        }
        return new Ast.Column(first.text(), identifier("a column name"), pos);
    }

    private Node call(String name, Pos pos) {
        if (peek().type() == TokenType.STAR) {
            Ast.Star star = new Ast.Star(null, Pos.of(next()));
            expect(TokenType.RIGHT_PAREN, "')'");
            return new Ast.Call(name, List.of(star), false, pos);
        }
        boolean distinct = acceptKeyword("DISTINCT");
        List<Node> args = new ArrayList<>();
        if (peek().type() != TokenType.RIGHT_PAREN) {
            do {
                args.add(expr());
            } while (accept(TokenType.COMMA));
        }
        expect(TokenType.RIGHT_PAREN, "')'");
        return new Ast.Call(name, List.copyOf(args), distinct, pos);
    }

    private static long integer(Token token) {
        try {
            return Long.parseLong(token.text());
        } catch (NumberFormatException e) {
            throw new SqlException("integer out of range: " + token.text(), token.line(), token.column());
        }
    }

    private static LocalDate date(Token token) {
        try {
            return LocalDate.parse(token.text());
        } catch (DateTimeParseException e) {
            throw new SqlException("invalid date '" + token.text() + "', expected YYYY-MM-DD",
                    token.line(), token.column());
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

    /** Exact unless it has an exponent or too many digits. */
    private static Number decimal(String text) {
        if (text.indexOf('e') < 0 && text.indexOf('E') < 0) {
            java.math.BigDecimal exact = new java.math.BigDecimal(text);
            if (exact.precision() <= columnar.types.Decimals.MAX_SCALE && exact.scale() <= columnar.types.Decimals.MAX_SCALE) {
                return exact;
            }
        }
        return Double.parseDouble(text);
    }
}
