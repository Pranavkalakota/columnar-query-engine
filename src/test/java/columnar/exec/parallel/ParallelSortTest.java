package columnar.exec.parallel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.exec.sort.SortKey;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ParallelSortTest {

    private static final Schema SCHEMA = Schema.of(Field.of("id", DataType.INT64), Field.of("i", DataType.INT32),
            Field.of("d", DataType.DOUBLE), Field.of("s", DataType.VARCHAR), Field.of("b", DataType.BOOLEAN));
    private static final double[] DOUBLES = {Double.NaN, -0.0, 0.0, 1.5, Double.NEGATIVE_INFINITY};
    private static final String[] STRINGS = {"", "a", "ab", "é", "～", "😀"};

    /** Few distinct values, so nearly every row ties with another. */
    private static InMemoryTable table(Random random, int rows) {
        List<VectorBatch> batches = new ArrayList<>();
        for (int start = 0; start < rows; start += 10) {
            int n = Math.min(10, rows - start);
            VectorBatch batch = VectorBatch.allocate(SCHEMA, 10);
            batch.setRowCount(n);
            for (int r = 0; r < n; r++) {
                ((LongVector) batch.column(0)).set(r, start + r);
                ((IntVector) batch.column(1)).set(r, random.nextInt(4));
                ((DoubleVector) batch.column(2)).set(r, DOUBLES[random.nextInt(DOUBLES.length)]);
                ((BooleanVector) batch.column(4)).set(r, random.nextBoolean());
                for (int c : new int[] {1, 2, 4}) {
                    if (random.nextInt(5) == 0) {
                        batch.column(c).setNull(r);
                    }
                }
                if (random.nextInt(5) == 0) {
                    ((StringVector) batch.column(3)).appendNull();
                } else {
                    ((StringVector) batch.column(3)).append(STRINGS[random.nextInt(STRINGS.length)]);
                }
            }
            batches.add(batch);
        }
        return InMemoryTable.of(SCHEMA, batches);
    }

    @Test
    @DisplayName("random keys, limits and threads keep one thread's exact order, ties included")
    void sameOrder() {
        Engine engine = new Engine();
        for (int seed = 0; seed < 300; seed++) {
            Random random = new Random(seed);
            List<SortKey> keys = new ArrayList<>();
            for (int k = random.nextInt(3); k >= 0; k--) {
                keys.add(new SortKey(SCHEMA.field(1 + random.nextInt(4)).name(), random.nextBoolean(),
                        random.nextBoolean()));
            }
            Plan sort = Plan.scan(table(random, random.nextInt(700))).sort(keys);
            Plan plan = random.nextBoolean() ? sort : sort.limit(random.nextInt(60));
            ExecConfig config = ExecConfig.vector().batchSize(1 + random.nextInt(30)).morselRows(30);
            List<List<Object>> one = engine.execute(plan, config).rows();
            for (int threads : new int[] {2, 3, 8, 32}) {
                assertEquals(one, engine.execute(plan, config.threads(threads)).rows(), "seed " + seed + " " + keys);
            }
        }
    }
}
