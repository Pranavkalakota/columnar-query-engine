package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GroupKeysTest {

    private static final Schema SCHEMA = Schema.of(Field.of("a", DataType.INT64), Field.of("b", DataType.VARCHAR));
    private static final int[] KEY_COLUMNS = {0, 1};

    /** A long and a string key, NULLs in both. */
    private static List<VectorBatch> batches(Random random, int rows, int batchSize, String[] strings) {
        List<VectorBatch> batches = new ArrayList<>();
        for (int start = 0; start < rows; start += batchSize) {
            int size = Math.min(batchSize, rows - start);
            VectorBatch batch = VectorBatch.allocate(SCHEMA, batchSize);
            for (int r = 0; r < size; r++) {
                ((LongVector) batch.column(0)).set(r, random.nextInt(40));
                if (random.nextInt(12) == 0) {
                    batch.column(0).setNull(r);
                }
                StringVector b = (StringVector) batch.column(1);
                if (random.nextInt(12) == 0) {
                    b.appendNull();
                } else {
                    b.append(strings[random.nextInt(strings.length)]);
                }
            }
            batch.setRowCount(size);
            batches.add(batch);
        }
        return batches;
    }

    private static List<Object> key(VectorBatch batch, int row) {
        return Arrays.asList(batch.column(0).valueAt(row), batch.column(1).valueAt(row));
    }

    /** Ordinals follow first-seen order; every lookup finds its own. */
    private static void check(GroupKeys keys, List<VectorBatch> batches) {
        Map<List<Object>, Integer> reference = new HashMap<>();
        for (VectorBatch batch : batches) {
            int[] ordinals = keys.ordinalsFor(batch);
            for (int r = 0; r < batch.rowCount(); r++) {
                Integer expected = reference.computeIfAbsent(key(batch, r), k -> reference.size());
                assertEquals(expected, ordinals[r], "row key " + key(batch, r));
            }
        }
        assertEquals(reference.size(), keys.groupCount());
        for (VectorBatch batch : batches) {
            for (int r = 0; r < batch.rowCount(); r++) {
                assertEquals(reference.get(key(batch, r)), keys.find(batch, r, KEY_COLUMNS));
            }
        }
    }

    @Test
    @DisplayName("with every key colliding, groups stay distinct and lookups exact")
    void constantHash() {
        String[] strings = {"", "a", "b", "ab", "ba", "😀", "long-ish string"};
        GroupKeys keys = new GroupKeys(SCHEMA, List.of("a", "b"), h -> 0);
        check(keys, batches(new Random(1L), 3_000, 97, strings));
    }

    @Test
    @DisplayName("strings with the same hash but different bytes stay apart")
    void equalHashDifferentValues() {
        String[] strings = {"Aa", "BB", "AaAa", "BBBB", "AaBB", "BBAa"};
        check(new GroupKeys(SCHEMA, List.of("a", "b")), batches(new Random(2L), 2_000, 64, strings));
    }

    @Test
    @DisplayName("a lookup for a missing key finds nothing and adds nothing")
    void absentKeys() {
        GroupKeys keys = new GroupKeys(SCHEMA, List.of("a", "b"), h -> 0);
        List<VectorBatch> inserted = batches(new Random(3L), 500, 50, new String[] {"x", "y"});
        inserted.forEach(keys::ordinalsFor);
        int groups = keys.groupCount();
        for (VectorBatch probe : batches(new Random(4L), 500, 50, new String[] {"p", "q"})) {
            for (int r = 0; r < probe.rowCount(); r++) {
                if (!probe.column(1).isNull(r)) {
                    assertEquals(-1, keys.find(probe, r, KEY_COLUMNS));
                }
            }
        }
        assertEquals(groups, keys.groupCount());
    }

    @Test
    @DisplayName("a million distinct groups survive every rehash on both engines")
    void millionGroups() {
        Schema schema = Schema.of(Field.of("k", DataType.INT64), Field.of("v", DataType.DOUBLE));
        int rows = 1_100_000;
        int distinct = 1_000_000;
        List<VectorBatch> batches = new ArrayList<>();
        Map<Long, long[]> reference = new HashMap<>();
        for (int start = 0; start < rows; start += 1024) {
            int size = Math.min(1024, rows - start);
            VectorBatch batch = VectorBatch.allocate(schema, 1024);
            for (int r = 0; r < size; r++) {
                long k = ((start + r) % distinct) * 7_919L;
                ((LongVector) batch.column(0)).set(r, k);
                ((DoubleVector) batch.column(1)).set(r, 1.0);
                reference.computeIfAbsent(k, x -> new long[1])[0]++;
            }
            batch.setRowCount(size);
            batches.add(batch);
        }
        Plan plan = Plan.scan(InMemoryTable.of(schema, batches))
                .aggregate(List.of("k"), List.of(Aggregate.countStar("n"), Aggregate.sum(Expr.col("v"), "s")));
        for (EngineKind kind : List.of(EngineKind.VECTOR, EngineKind.ROW_TUNED)) {
            List<List<Object>> result = new Engine().execute(plan, ExecConfig.of(kind)).rows();
            assertEquals(distinct, result.size(), kind + " group count");
            for (List<Object> row : result) {
                long expected = reference.get((Long) row.get(0))[0];
                assertEquals(expected, row.get(1), kind + " count for " + row.get(0));
                assertEquals((double) expected, row.get(2), kind + " sum for " + row.get(0));
            }
        }
    }
}
