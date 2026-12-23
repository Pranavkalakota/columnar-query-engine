package columnar.expr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.exec.row.ObjectRow;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DecimalEvaluatorTest {

    private static final Schema S = Schema.of(Field.decimal("x", 2), Field.decimal("z", 4),
            Field.of("i", DataType.INT32), Field.of("f", DataType.DOUBLE));

    /** Row: x 12.34, z -0.0050, i 3, f 0.5. */
    private static Object eval(Expr e) {
        ObjectRow row = new ObjectRow(S);
        row.set(0, 1234L);
        row.set(1, -50L);
        row.set(2, 3);
        row.set(3, 0.5);
        return new RowEvaluator(e, S).evaluate(row);
    }

    @Test
    @DisplayName("DECIMAL arithmetic yields unscaled longs at the inferred scale")
    void arithmetic() {
        Expr x = Expr.col("x");
        Expr z = Expr.col("z");
        assertEquals(123_350L, eval(x.binary(BinaryOp.ADD, z)));
        assertEquals(-61_700L, eval(x.binary(BinaryOp.MULTIPLY, z)));
        assertEquals(1434L, eval(x.binary(BinaryOp.ADD, Expr.col("i")).binary(BinaryOp.SUBTRACT, Expr.lit(1L))));
        assertEquals(-1234L, eval(x.negate()));
        assertEquals(3702L, eval(Expr.col("i").binary(BinaryOp.MULTIPLY, x)));
    }

    @Test
    @DisplayName("beside a DOUBLE, or divided, a DECIMAL becomes its double value")
    void doubles() {
        Expr x = Expr.col("x");
        assertEquals(12.84, (double) eval(x.binary(BinaryOp.ADD, Expr.col("f"))), 1e-12);
        assertEquals(6.17, (double) eval(x.binary(BinaryOp.DIVIDE, Expr.lit(2L))), 1e-12);
        assertEquals(true, eval(x.binary(BinaryOp.GREATER, Expr.lit(12.3))));
        assertEquals(true, eval(Expr.col("f").binary(BinaryOp.EQUAL, Expr.decimal("0.50"))));
    }

    @Test
    @DisplayName("comparisons, IN and CASE are exact across scales")
    void comparisons() {
        Expr x = Expr.col("x");
        assertEquals(true, eval(x.binary(BinaryOp.EQUAL, Expr.decimal("12.340"))));
        assertEquals(false, eval(x.binary(BinaryOp.GREATER, Expr.decimal("12.341"))));
        assertEquals(true, eval(Expr.col("i").binary(BinaryOp.LESS, Expr.decimal("3.01"))));
        assertEquals(true, eval(new Expr.In(x, List.of(Expr.lit(12L), Expr.decimal("12.3400")))));
        assertEquals(false, eval(new Expr.In(x, List.of(Expr.lit(12L), Expr.lit(12.3)))));
        Expr c = Expr.cases(List.of(Expr.when(Expr.col("i").binary(BinaryOp.GREATER, Expr.lit(5L)), x)),
                Expr.col("z"));
        assertEquals(-50L, eval(c));
    }

    @Test
    @DisplayName("an overflowing product throws instead of wrapping")
    void overflow() {
        Expr big = Expr.decimal("999999999.99");
        Expr e = big.binary(BinaryOp.MULTIPLY, big);
        assertThrows(ArithmeticException.class, () -> eval(e));
    }
}
