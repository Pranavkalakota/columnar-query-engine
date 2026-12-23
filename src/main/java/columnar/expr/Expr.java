package columnar.expr;

import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Field;
import columnar.types.Schema;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** An expression tree. Immutable, and shared by every execution engine. */
public sealed interface Expr {

    /** The type this expression produces. */
    DataType type(Schema schema);

    /** Digits after the point of a DECIMAL result. */
    default int scale(Schema schema) {
        if (type(schema) != DataType.DECIMAL) {
            return 0;
        }
        int scale = switch (this) {
            case ColumnRef c -> schema.field(schema.requireIndexOf(c.name())).scale();
            case Literal l -> l.value() == null ? 0 : ((BigDecimal) l.value()).scale();
            case Unary u -> u.input().scale(schema);
            case Binary b -> b.op() == BinaryOp.MULTIPLY ? b.left().scale(schema) + b.right().scale(schema)
                    : Math.max(b.left().scale(schema), b.right().scale(schema));
            case Case c -> {
                int most = c.otherwise() == null ? 0 : c.otherwise().scale(schema);
                for (When w : c.whens()) {
                    most = Math.max(most, w.value().scale(schema));
                }
                yield most;
            }
            default -> 0;
        };
        if (scale > Decimals.MAX_SCALE) {
            throw new IllegalArgumentException("DECIMAL scale " + scale + " needs more than 18 digits: " + this);
        }
        return scale;
    }

    /** The field this expression fills, scale included. */
    default Field field(String name, Schema schema) {
        return new Field(name, type(schema), true, scale(schema));
    }

    /** An exact DECIMAL constant, scaled by its own digits. */
    static Literal decimal(String value) {
        return new Literal(new BigDecimal(value), DataType.DECIMAL);
    }

    static ColumnRef col(String name) {
        return new ColumnRef(name);
    }

    static Literal lit(long value) {
        return new Literal(value, DataType.INT64);
    }

    static Literal lit(double value) {
        return new Literal(value, DataType.DOUBLE);
    }

    static Literal lit(String value) {
        return new Literal(value, DataType.VARCHAR);
    }

    static Literal lit(boolean value) {
        return new Literal(value, DataType.BOOLEAN);
    }

    /** A DATE literal, as days since 1970-01-01. */
    static Literal date(String isoDate) {
        return new Literal((int) LocalDate.parse(isoDate).toEpochDay(), DataType.DATE);
    }

    /** A NULL of a known type. */
    static Literal nul(DataType type) {
        return new Literal(null, type);
    }

    static Unary not(Expr input) {
        return new Unary(UnaryOp.NOT, input);
    }

    default Unary negate() {
        return new Unary(UnaryOp.NEGATE, this);
    }

    default Unary isNull() {
        return new Unary(UnaryOp.IS_NULL, this);
    }

    default Unary isNotNull() {
        return new Unary(UnaryOp.IS_NOT_NULL, this);
    }

    default Binary binary(BinaryOp op, Expr right) {
        return new Binary(op, this, right);
    }

    static When when(Expr condition, Expr value) {
        return new When(condition, value);
    }

    /** With no ELSE, unmatched rows are NULL. */
    static Case cases(List<When> whens, Expr otherwise) {
        return new Case(whens, otherwise);
    }

    default In in(Literal... values) {
        return new In(this, List.of(values));
    }

    /** % matches any run, _ one character; no escape. */
    default Like like(String pattern) {
        return new Like(this, pattern);
    }

    /** Any two numerics, or matching types. */
    private static boolean comparable(DataType l, DataType r) {
        return l == r || (l.isNumeric() && r.isNumeric());
    }

    /** A column reference, resolved against the schema. */
    record ColumnRef(String name) implements Expr {
        public ColumnRef {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("a column reference needs a name");
            }
        }

        @Override
        public DataType type(Schema schema) {
            return schema.field(schema.requireIndexOf(name)).type();
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** A constant. */
    record Literal(Object value, DataType type) implements Expr {
        public Literal {
            if (type == null) {
                throw new IllegalArgumentException("a literal needs a type");
            }
        }

        @Override
        public DataType type(Schema schema) {
            return type;
        }

        @Override
        public String toString() {
            if (value != null && type == DataType.DATE) {
                return "DATE '" + LocalDate.ofEpochDay((Integer) value) + "'";
            }
            if (value instanceof String text) {
                return "'" + text.replace("'", "''") + "'";
            }
            return value == null ? "NULL" : String.valueOf(value);
        }
    }

    /** One operand and an operator. */
    record Unary(UnaryOp op, Expr input) implements Expr {
        public Unary {
            if (op == null || input == null) {
                throw new IllegalArgumentException("a unary expression needs an operator and an operand");
            }
        }

        @Override
        public DataType type(Schema schema) {
            DataType in = input.type(schema);
            return switch (op) {
                case NOT -> {
                    if (in != DataType.BOOLEAN) {
                        throw new IllegalArgumentException("NOT needs a boolean, got " + in);
                    }
                    yield DataType.BOOLEAN;
                }
                case NEGATE -> {
                    if (!in.isNumeric()) {
                        throw new IllegalArgumentException("cannot negate " + in);
                    }
                    yield in;
                }
                case IS_NULL, IS_NOT_NULL -> DataType.BOOLEAN;
            };
        }

        @Override
        public String toString() {
            return switch (op) {
                case NOT -> "(NOT " + input + ")";
                case NEGATE -> "(-" + input + ")";
                case IS_NULL -> "(" + input + " IS NULL)";
                case IS_NOT_NULL -> "(" + input + " IS NOT NULL)";
            };
        }
    }

    /** Two operands and an operator. */
    record Binary(BinaryOp op, Expr left, Expr right) implements Expr {
        public Binary {
            if (op == null || left == null || right == null) {
                throw new IllegalArgumentException("a binary expression needs an operator and both sides");
            }
        }

        @Override
        public DataType type(Schema schema) {
            DataType l = left.type(schema);
            DataType r = right.type(schema);
            if (op.isLogical()) {
                require(l == DataType.BOOLEAN && r == DataType.BOOLEAN, op + " needs booleans, got " + l + " and " + r);
                return DataType.BOOLEAN;
            }
            if (op.isComparison()) {
                require(Expr.comparable(l, r), "cannot compare " + l + " with " + r);
                return DataType.BOOLEAN;
            }
            return op == BinaryOp.DIVIDE ? l.divideType(r) : DataType.widen(l, r);
        }

        private static void require(boolean ok, String message) {
            if (!ok) {
                throw new IllegalArgumentException(message);
            }
        }

        @Override
        public String toString() {
            return "(" + left + " " + op + " " + right + ")";
        }
    }

    /** One WHEN of a CASE; not an expression by itself. */
    record When(Expr condition, Expr value) {
        public When {
            if (condition == null || value == null) {
                throw new IllegalArgumentException("a WHEN needs a condition and a value");
            }
        }
    }

    /** The first WHEN whose condition is TRUE picks the value. */
    record Case(List<When> whens, Expr otherwise) implements Expr {
        public Case {
            whens = List.copyOf(whens);
            if (whens.isEmpty()) {
                throw new IllegalArgumentException("a CASE needs at least one WHEN");
            }
        }

        @Override
        public DataType type(Schema schema) {
            DataType type = null;
            for (When when : whens) {
                DataType condition = when.condition().type(schema);
                if (condition != DataType.BOOLEAN) {
                    throw new IllegalArgumentException("a WHEN needs a boolean, got " + condition);
                }
                type = merge(type, when.value().type(schema));
            }
            return otherwise == null ? type : merge(type, otherwise.type(schema));
        }

        private static DataType merge(DataType a, DataType b) {
            if (a != null && !comparable(a, b)) {
                throw new IllegalArgumentException("CASE mixes " + a + " and " + b);
            }
            return a == null ? b : DataType.widen(a, b);
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder("(CASE");
            whens.forEach(w -> out.append(" WHEN ").append(w.condition()).append(" THEN ").append(w.value()));
            return out.append(otherwise == null ? "" : " ELSE " + otherwise).append(" END)").toString();
        }
    }

    /** Membership in a list of constants. */
    record In(Expr input, List<Literal> values) implements Expr {
        public In {
            values = List.copyOf(values);
            if (input == null || values.isEmpty()) {
                throw new IllegalArgumentException("IN needs an input and at least one value");
            }
        }

        @Override
        public DataType type(Schema schema) {
            DataType in = input.type(schema);
            for (Literal value : values) {
                if (!comparable(in, value.type())) {
                    throw new IllegalArgumentException("cannot compare " + in + " with " + value.type());
                }
            }
            return DataType.BOOLEAN;
        }

        @Override
        public String toString() {
            return "(" + input + " IN " + values + ")";
        }
    }

    /** A LIKE pattern match, case-sensitive. */
    record Like(Expr input, String pattern) implements Expr {
        public Like {
            if (input == null || pattern == null) {
                throw new IllegalArgumentException("LIKE needs an input and a pattern");
            }
        }

        @Override
        public DataType type(Schema schema) {
            DataType in = input.type(schema);
            if (in != DataType.VARCHAR) {
                throw new IllegalArgumentException("LIKE needs a string, got " + in);
            }
            return DataType.BOOLEAN;
        }

        @Override
        public String toString() {
            return "(" + input + " LIKE '" + pattern + "')";
        }
    }
}
