package columnar.sql;

import columnar.expr.BinaryOp;
import java.util.List;

/** Parsed SQL before names and types are resolved. */
public final class Ast {

    private Ast() {
    }

    /** Where a node starts in the SQL text. */
    public record Pos(int line, int column) {

        static Pos of(Token token) {
            return new Pos(token.line(), token.column());
        }
    }

    /** Every expression node; each knows where it starts. */
    public sealed interface Node permits Column, Star, Literal, Negate, Not, Binary, IsNull, Between, In, Like,
            Case, Cast, Call {

        Pos pos();
    }

    /** A column, its table qualifier null when unqualified. */
    public record Column(String table, String name, Pos pos) implements Node {
    }

    /** {@code *} or {@code t.*}, in SELECT or COUNT. */
    public record Star(String table, Pos pos) implements Node {
    }

    public enum LiteralKind { INTEGER, DECIMAL, STRING, DATE, BOOLEAN, NULL }

    /** Value is Long, Double, String, LocalDate, Boolean or null. */
    public record Literal(LiteralKind kind, Object value, Pos pos) implements Node {
    }

    public record Negate(Node input, Pos pos) implements Node {
    }

    public record Not(Node input, Pos pos) implements Node {
    }

    public record Binary(BinaryOp op, Node left, Node right, Pos pos) implements Node {
    }

    public record IsNull(Node input, boolean negated, Pos pos) implements Node {
    }

    public record Between(Node input, Node low, Node high, boolean negated, Pos pos) implements Node {
    }

    public record In(Node input, List<Node> values, boolean negated, Pos pos) implements Node {
    }

    public record Like(Node input, Node pattern, boolean negated, Pos pos) implements Node {
    }

    public record When(Node condition, Node value) {
    }

    /** Otherwise is null when there is no ELSE. */
    public record Case(List<When> whens, Node otherwise, Pos pos) implements Node {
    }

    /** Type is the upper-cased name as written. */
    public record Cast(Node input, String type, Pos pos) implements Node {
    }

    /** Name is upper-cased; COUNT(*) has a single Star argument. */
    public record Call(String name, List<Node> args, boolean distinct, Pos pos) implements Node {
    }

    /** Alias is null when none was written. */
    public record SelectItem(Node expr, String alias) {
    }

    public record TableRef(String name, String alias, Pos pos) {
    }

    /** On is null for a comma join. */
    public record Join(TableRef table, Node on, boolean left) {
        public Join(TableRef table, Node on) {
            this(table, on, false);
        }
    }

    /** NullsFirst is null when the query does not say. */
    public record OrderItem(Node expr, boolean descending, Boolean nullsFirst) {
    }

    /** Optional parts are null or empty when absent. */
    public record Select(boolean explain, boolean distinct, List<SelectItem> items, TableRef from, List<Join> joins,
            Node where, List<Node> groupBy, Node having, List<OrderItem> orderBy, Long limit) {
    }
}
