package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.exec.agg.Aggregate;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.VectorBatch;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.DoubleSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** How far a plain double sum drifts, measured, not assumed. */
class DoubleSumPrecisionTest {

    private static final int ROWS = 2_000_000;

    private static double[] values(DoubleSupplier next) {
        double[] out = new double[ROWS];
        for (int i = 0; i < ROWS; i++) {
            out[i] = next.getAsDouble();
        }
        return out;
    }

    private static double naive(double[] v) {
        double sum = 0;
        for (double x : v) {
            sum += x;
        }
        return sum;
    }

    /** Compensated summation, carrying the lost low bits forward. */
    private static double kahan(double[] v) {
        double sum = 0;
        double carry = 0;
        for (double x : v) {
            double y = x - carry;
            double t = sum + y;
            carry = (t - sum) - y;
            sum = t;
        }
        return sum;
    }

    private static BigDecimal exact(double[] v) {
        BigDecimal sum = BigDecimal.ZERO;
        for (double x : v) {
            sum = sum.add(new BigDecimal(x));
        }
        return sum;
    }

    private static double relativeError(double approx, BigDecimal exact) {
        BigDecimal diff = new BigDecimal(approx).subtract(exact).abs();
        return diff.divide(exact.abs(), MathContext.DECIMAL64).doubleValue();
    }

    private static InMemoryTable table(double[] v) {
        Schema schema = Schema.of(Field.of("x", DataType.DOUBLE));
        List<VectorBatch> batches = new ArrayList<>();
        for (int start = 0; start < v.length; start += 1024) {
            int size = Math.min(1024, v.length - start);
            VectorBatch batch = VectorBatch.allocate(schema, 1024);
            System.arraycopy(v, start, ((DoubleVector) batch.column(0)).values(), 0, size);
            batch.setRowCount(size);
            batches.add(batch);
        }
        return InMemoryTable.of(schema, batches);
    }

    @Test
    @DisplayName("on TPC-H-like prices the engines' sum stays far inside the 1e-9 tolerance")
    void pricesDriftLittle() {
        Random random = new Random(20261204L);
        double[] v = values(() -> (90_000 + random.nextInt(10_410_001)) / 100.0);
        BigDecimal exact = exact(v);
        double naiveError = relativeError(naive(v), exact);
        double kahanError = relativeError(kahan(v), exact);
        System.out.printf("prices, %,d rows: naive %.3e, Kahan %.3e relative error%n", ROWS, naiveError, kahanError);
        assertTrue(naiveError < 1e-12, "plain summation drifted by " + naiveError);
        assertTrue(kahanError <= naiveError, "Kahan should never be worse here");
        Plan plan = Plan.scan(table(v)).aggregate(List.of(), List.of(Aggregate.sum(Expr.col("x"), "s")));
        for (EngineKind kind : EngineKind.values()) {
            assertEquals(naive(v), new Engine().execute(plan, ExecConfig.of(kind)).value(0, 0),
                    kind + " sums left to right, bit for bit");
        }
    }

    @Test
    @DisplayName("mixed magnitudes and signs show where plain summation loses ground")
    void mixedMagnitudesDriftMore() {
        Random random = new Random(7L);
        double[] v = values(() -> (random.nextBoolean() ? 1 : -1) * Math.pow(10, -3 + random.nextInt(16))
                * (1 + random.nextDouble()));
        BigDecimal exact = exact(v);
        double naiveError = relativeError(naive(v), exact);
        double kahanError = relativeError(kahan(v), exact);
        System.out.printf("mixed, %,d rows: naive %.3e, Kahan %.3e relative error%n", ROWS, naiveError, kahanError);
        assertTrue(kahanError <= naiveError, "Kahan should be at least as close");
    }
}
