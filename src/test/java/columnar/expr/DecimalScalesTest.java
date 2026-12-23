package columnar.expr;

import static org.junit.jupiter.api.Assertions.assertEquals;

import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DecimalScalesTest {

    private static final Schema S = Schema.of(Field.decimal("x", 2), Field.decimal("z", 4),
            Field.of("i", DataType.INT32), Field.of("f", DataType.DOUBLE));

    private static String aligned(Expr e) {
        return DecimalScales.align(e, S).toString();
    }

    @Test
    @DisplayName("sums and comparisons raise the smaller scale by multiplying by 1.00")
    void raisesScales() {
        Expr x = Expr.col("x");
        assertEquals("((x * 1.00) + z)", aligned(x.binary(BinaryOp.ADD, Expr.col("z"))));
        assertEquals("((i * 1.00) < x)", aligned(Expr.col("i").binary(BinaryOp.LESS, x)));
        assertEquals("(x > 2.50)", aligned(x.binary(BinaryOp.GREATER, Expr.decimal("2.5"))));
        assertEquals("(x = 3.00)", aligned(x.binary(BinaryOp.EQUAL, Expr.lit(3L))));
        assertEquals("(((x * 10) * 1.00) = (z * 1))", aligned(x.binary(BinaryOp.MULTIPLY, Expr.lit(10L))
                .binary(BinaryOp.EQUAL, Expr.col("z").binary(BinaryOp.MULTIPLY, Expr.lit(1L)))));
    }

    @Test
    @DisplayName("products, doubles and already-equal scales are left alone")
    void leavesTheRest() {
        Expr x = Expr.col("x");
        assertEquals("(x * z)", aligned(x.binary(BinaryOp.MULTIPLY, Expr.col("z"))));
        assertEquals("(x + f)", aligned(x.binary(BinaryOp.ADD, Expr.col("f"))));
        assertEquals("(x - x)", aligned(x.binary(BinaryOp.SUBTRACT, x)));
        Expr once = DecimalScales.align(x.binary(BinaryOp.ADD, Expr.col("z")), S);
        assertEquals(once.toString(), aligned(once));
    }

    @Test
    @DisplayName("CASE branches and IN lists meet at the widest scale")
    void branchesAndLists() {
        Expr x = Expr.col("x");
        Expr c = Expr.cases(List.of(Expr.when(Expr.col("i").binary(BinaryOp.GREATER, Expr.lit(1L)), x)),
                Expr.lit(0L));
        assertEquals("(CASE WHEN (i > 1) THEN x ELSE 0.00 END)", aligned(c));
        Expr in = new Expr.In(x, List.of(Expr.decimal("1.5"), Expr.lit(2L), Expr.decimal("0.125")));
        assertEquals("((x * 1.0) IN [1.500, 2.000, 0.125])", aligned(in));
    }
}
