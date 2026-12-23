package columnar.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DecimalScaleTest {

    private static final Schema S = Schema.of(Field.decimal("x", 2), Field.decimal("y", 2),
            Field.of("i", DataType.INT32), Field.of("f", DataType.DOUBLE), Field.decimal("z", 4));

    private static Expr col(String name) {
        return Expr.col(name);
    }

    @Test
    @DisplayName("result types and scales follow DuckDB's, operation by operation")
    void scalesMatchDuckDb() {
        Expr x = col("x");
        Expr y = col("y");
        check("DECIMAL 2", x.binary(BinaryOp.ADD, y));
        check("DECIMAL 4", x.binary(BinaryOp.MULTIPLY, y));
        check("DECIMAL 6", x.binary(BinaryOp.MULTIPLY, y).binary(BinaryOp.MULTIPLY, x));
        check("DOUBLE 0", x.binary(BinaryOp.DIVIDE, y));
        check("DECIMAL 2", x.binary(BinaryOp.ADD, col("i")));
        check("DECIMAL 2", x.binary(BinaryOp.MULTIPLY, col("i")));
        check("DOUBLE 0", x.binary(BinaryOp.ADD, col("f")));
        check("DECIMAL 2", x.negate());
        check("DECIMAL 4", x.binary(BinaryOp.SUBTRACT, col("z")));
        check("DECIMAL 4", Expr.lit(100L).binary(BinaryOp.MULTIPLY, Expr.decimal("1.00"))
                .binary(BinaryOp.MULTIPLY, x));
        check("DECIMAL 2", Expr.lit(1L).binary(BinaryOp.SUBTRACT, y));
        check("DECIMAL 4", Expr.cases(List.of(Expr.when(col("i").binary(BinaryOp.GREATER, Expr.lit(1L)), x)),
                x.binary(BinaryOp.MULTIPLY, y)));
        check("DECIMAL 2", Expr.cases(List.of(Expr.when(col("i").binary(BinaryOp.GREATER, Expr.lit(1L)), x)),
                Expr.lit(0L)));
        check("DECIMAL 1", Expr.decimal("0.1").binary(BinaryOp.ADD, Expr.decimal("0.2")));
        check("BOOLEAN 0", x.binary(BinaryOp.GREATER, col("f")));
    }

    private static void check(String expected, Expr e) {
        assertEquals(expected, e.type(S) + " " + e.scale(S), e.toString());
    }

    @Test
    @DisplayName("a product past 18 digits after the point is refused, not wrapped")
    void scaleOverflow() {
        Expr wide = col("z");
        for (int i = 0; i < 4; i++) {
            wide = wide.binary(BinaryOp.MULTIPLY, col("z"));
        }
        Expr tooWide = wide;
        assertThrows(IllegalArgumentException.class, () -> tooWide.scale(S));
    }
}
