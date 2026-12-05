package columnar.expr.vec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.VectorBatch;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NullCheckTest {

    private static final Schema SCHEMA = Schema.of(Field.of("x", DataType.DOUBLE));

    private static int[] reference(boolean[] isNull, int[] sel, int n, boolean wantNull) {
        int[] out = new int[n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            int r = sel == null ? i : sel[i];
            if (isNull[r] == wantNull) {
                out[k++] = r;
            }
        }
        return Arrays.copyOf(out, k);
    }

    @Test
    @DisplayName("IS [NOT] NULL matches a scalar reference on 10,000 random batches")
    void matchesScalarReference() {
        Random random = new Random(20261205L);
        for (int trial = 0; trial < 10_000; trial++) {
            int size = random.nextInt(41);
            int density = trial % 4;
            VectorBatch batch = VectorBatch.allocate(SCHEMA, Math.max(size, 1));
            DoubleVector x = (DoubleVector) batch.column(0);
            boolean[] isNull = new boolean[size];
            for (int i = 0; i < size; i++) {
                isNull[i] = density == 1 || density == 2 && i % 2 == 0 || density == 3 && random.nextInt(3) == 0;
                if (isNull[i]) {
                    x.setNull(i);
                } else {
                    x.set(i, i);
                }
            }
            batch.setRowCount(size);
            int[] sel = new int[size];
            int n = 0;
            for (int i = 0; i < size; i++) {
                if (random.nextBoolean()) {
                    sel[n++] = i;
                }
            }
            for (boolean wantNull : new boolean[] {true, false}) {
                NullCheck check = new NullCheck(0, wantNull);
                int[] out = new int[size];
                String where = "trial " + trial + " wantNull " + wantNull;
                assertArrayEquals(reference(isNull, null, size, wantNull),
                        Arrays.copyOf(out, check.selectAll(batch, size, out)), where + " dense");
                assertArrayEquals(reference(isNull, sel, n, wantNull),
                        Arrays.copyOf(out, check.selectFrom(batch, sel, n, out)), where + " selected");
            }
        }
    }
}
