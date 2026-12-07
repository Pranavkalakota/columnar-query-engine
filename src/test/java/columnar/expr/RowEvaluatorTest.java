package columnar.expr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.differential.DuckDbOracle;
import columnar.exec.row.BatchRow;
import columnar.exec.row.ObjectRow;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RowEvaluatorTest {

    private static final Schema BOOLS = Schema.of(
            Field.of("a", DataType.BOOLEAN), Field.of("b", DataType.BOOLEAN));
    private static final Boolean[] VALUES = {Boolean.TRUE, Boolean.FALSE, null};

    private static String sql(Boolean v) {
        return v == null ? "CAST(NULL AS BOOLEAN)" : v.toString();
    }
    private static List<Object> evaluateAll(BinaryOp op) {
        VectorBatch batch = VectorBatch.allocate(BOOLS, 9);
        int row = 0;
        for (Boolean a : VALUES) {
            for (Boolean b : VALUES) {
                set(batch, 0, row, a);
                set(batch, 1, row, b);
                row++;
            }
        }
        batch.setRowCount(9);
        RowEvaluator evaluator = new RowEvaluator(Expr.col("a").binary(op, Expr.col("b")), BOOLS);
        BatchRow cursor = new BatchRow(batch);
        List<Object> results = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            cursor.position(i);
            results.add(evaluator.evaluate(cursor));
        }
        return results;
    }

    private static void set(VectorBatch batch, int column, int row, Boolean value) {
        if (value == null) {
            batch.column(column).setNull(row);
        } else {
            ((BooleanVector) batch.column(column)).set(row, value);
        }
    }

    private static List<Object> oracleAll(DuckDbOracle oracle, BinaryOp op) {
        List<Object> expected = new ArrayList<>();
        for (Boolean a : VALUES) {
            for (Boolean b : VALUES) {
                expected.add(oracle.query("SELECT %s %s %s".formatted(sql(a), op, sql(b)))
                        .rows().get(0).get(0));
            }
        }
        return expected;
    }

    @Test
    @DisplayName("three-valued AND and OR match DuckDB across all nine combinations")
    void threeValuedLogicMatchesTheOracle() {
        Expr and = Expr.col("a").binary(BinaryOp.AND, Expr.col("b"));
        assertEquals(DataType.BOOLEAN, new RowEvaluator(and, BOOLS).type());
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            for (BinaryOp op : new BinaryOp[] {BinaryOp.AND, BinaryOp.OR}) {
                assertEquals(oracleAll(oracle, op), evaluateAll(op), op.toString());
            }
        }
    }

    @Test
    @DisplayName("the decisive operand wins even when the other side is NULL")
    void decisiveOperandWinsOverNull() {
        List<Object> and = evaluateAll(BinaryOp.AND);
        List<Object> or = evaluateAll(BinaryOp.OR);
        assertNull(and.get(2), "TRUE AND NULL is NULL");
        assertEquals(false, and.get(7), "NULL AND FALSE is FALSE, not NULL");
        assertEquals(true, or.get(6), "NULL OR TRUE is TRUE, not NULL");
        assertNull(or.get(7), "NULL OR FALSE is NULL");
        assertNull(and.get(8), "NULL AND NULL is NULL");
    }

    @Test
    @DisplayName("NOT, IS NULL and IS NOT NULL match DuckDB on TRUE, FALSE and NULL")
    void unaryTruthTables() {
        Schema one = Schema.of(Field.of("a", DataType.BOOLEAN));
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            for (UnaryOp op : List.of(UnaryOp.NOT, UnaryOp.IS_NULL, UnaryOp.IS_NOT_NULL)) {
                for (Boolean value : VALUES) {
                    String text = switch (op) {
                        case NOT -> "NOT " + sql(value);
                        case IS_NULL -> sql(value) + " IS NULL";
                        default -> sql(value) + " IS NOT NULL";
                    };
                    ObjectRow row = new ObjectRow(one);
                    row.set(0, value);
                    Object actual = new RowEvaluator(new Expr.Unary(op, Expr.col("a")), one).evaluate(row);
                    assertEquals(oracle.query("SELECT " + text).rows().get(0).get(0), actual, text);
                }
            }
        }
    }

    @Test
    @DisplayName("string comparisons use DuckDB's code point order")
    void stringsCompareByCodePoint() {
        Schema one = Schema.of(Field.of("s", DataType.VARCHAR));
        String[] strings = {"", "a", "ab", "\u00e9", "\uff5e", "\ud83d\ude00"};
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            for (BinaryOp op : List.of(BinaryOp.LESS, BinaryOp.GREATER_OR_EQUAL, BinaryOp.EQUAL)) {
                for (String a : strings) {
                    for (String b : strings) {
                        ObjectRow row = new ObjectRow(one);
                        row.set(0, a);
                        Object actual = new RowEvaluator(Expr.col("s").binary(op, Expr.lit(b)), one).evaluate(row);
                        String text = "'%s' %s '%s'".formatted(a, op, b);
                        assertEquals(oracle.query("SELECT " + text).rows().get(0).get(0), actual, text);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("negation keeps the type, and overflow fails as it does in DuckDB")
    void negation() {
        Schema numbers = Schema.of(Field.of("i", DataType.INT32), Field.of("l", DataType.INT64),
                Field.of("d", DataType.DOUBLE));
        ObjectRow row = new ObjectRow(numbers);
        row.set(0, 5);
        row.set(1, 7L);
        row.set(2, 2.5);
        assertEquals(-5, new RowEvaluator(Expr.col("i").negate(), numbers).evaluate(row));
        assertEquals(-7L, new RowEvaluator(Expr.col("l").negate(), numbers).evaluate(row));
        assertEquals(-2.5, new RowEvaluator(Expr.col("d").negate(), numbers).evaluate(row));
        row.set(0, Integer.MIN_VALUE);
        row.set(1, Long.MIN_VALUE);
        assertThrows(ArithmeticException.class, () -> new RowEvaluator(Expr.col("i").negate(), numbers).evaluate(row));
        assertThrows(ArithmeticException.class, () -> new RowEvaluator(Expr.col("l").negate(), numbers).evaluate(row));
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            assertThrows(DuckDbOracle.OracleException.class,
                    () -> oracle.query("SELECT -x FROM (SELECT CAST(-2147483648 AS INTEGER) AS x)"));
            assertThrows(DuckDbOracle.OracleException.class,
                    () -> oracle.query("SELECT -x FROM (SELECT CAST(-9223372036854775808 AS BIGINT) AS x)"));
        }
        row.set(0, null);
        assertNull(new RowEvaluator(Expr.col("i").negate(), numbers).evaluate(row), "-NULL is NULL");
    }
}
