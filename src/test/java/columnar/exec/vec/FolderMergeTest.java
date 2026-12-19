package columnar.exec.vec;

import static org.junit.jupiter.api.Assertions.assertEquals;

import columnar.exec.agg.Aggregate;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Folding in parts and merging must equal folding once. */
class FolderMergeTest {

    private static final Schema SCHEMA = Schema.of(Field.of("k", DataType.VARCHAR), Field.of("i", DataType.INT32),
            Field.of("l", DataType.INT64), Field.of("d", DataType.DOUBLE), Field.of("s", DataType.VARCHAR));

    /** Doubles are small integers, so every sum is exact. */
    private static VectorBatch batch(Random random, int keys) {
        int rows = random.nextInt(200);
        VectorBatch batch = VectorBatch.allocate(SCHEMA, 200);
        for (int r = 0; r < rows; r++) {
            ((IntVector) batch.column(1)).set(r, random.nextInt(2000) - 1000);
            ((LongVector) batch.column(2)).set(r, random.nextLong() >> 20);
            ((DoubleVector) batch.column(3)).set(r, random.nextInt(50) == 0 ? Double.NaN : random.nextInt(99) - 50);
            for (int c : new int[] {0, 4}) {
                StringVector v = (StringVector) batch.column(c);
                if (random.nextInt(6) == 0) {
                    v.appendNull();
                } else {
                    v.append("k" + random.nextInt(keys));
                }
            }
            for (int c = 1; c < 4; c++) {
                if (random.nextInt(4) == 0) {
                    batch.column(c).setNull(r);
                }
            }
        }
        batch.setRowCount(rows);
        return batch;
    }

    /** Every function over every type, kernels and row fallbacks. */
    private static List<Aggregate> aggregates() {
        List<Aggregate> out = new ArrayList<>(List.of(Aggregate.countStar("n")));
        Expr longs = Expr.col("l").binary(BinaryOp.ADD, Expr.col("i"));
        Expr doubles = Expr.col("d").binary(BinaryOp.MULTIPLY, Expr.lit(2.0));
        for (Expr e : List.of(Expr.col("i"), Expr.col("l"), Expr.col("d"), longs, doubles)) {
            out.add(Aggregate.sum(e, "sum" + e));
            out.add(Aggregate.avg(e, "avg" + e));
        }
        for (String c : List.of("i", "l", "d", "s")) {
            out.add(Aggregate.min(Expr.col(c), "min" + c));
            out.add(Aggregate.max(Expr.col(c), "max" + c));
            out.add(Aggregate.count(Expr.col(c), "count" + c));
        }
        out.add(Aggregate.max(longs, "maxExpr"));
        out.add(Aggregate.count(longs, "countExpr"));
        return out;
    }

    /** One worker's table and folders. */
    private static final class Part {
        final GroupKeys keys = new GroupKeys(SCHEMA, List.of("k"));
        final List<GroupFolder> folders = aggregates().stream().map(a -> GroupFolder.forAggregate(a, SCHEMA)).toList();

        void fold(VectorBatch batch) {
            int[] ordinals = keys.ordinalsFor(batch);
            for (GroupFolder f : folders) {
                f.ensure(keys.groupCount());
                f.fold(batch, ordinals, batch.selectedCount());
            }
        }

        void merge(Part other) {
            int[] groupOf = keys.absorb(other.keys);
            for (int f = 0; f < folders.size(); f++) {
                folders.get(f).ensure(keys.groupCount());
                folders.get(f).merge(other.folders.get(f), groupOf, groupOf.length);
            }
        }

        Map<Object, List<Object>> results() {
            Map<Object, List<Object>> out = new HashMap<>();
            for (int g = 0; g < keys.groupCount(); g++) {
                VectorBatch key = VectorBatch.allocate(keys.schema(), 1);
                keys.writeKey(g, key, 0);
                List<Object> row = new ArrayList<>();
                for (GroupFolder f : folders) {
                    Object v = f.result(g);
                    row.add(v instanceof Double d && d == 0 ? (Object) 0.0 : v);
                }
                assertEquals(null, out.put(key.column(0).valueAt(0), row), "a key must have one group");
            }
            return out;
        }
    }

    @Test
    @DisplayName("any split of the batches merges to the same groups and values")
    void mergeEqualsOneFold() {
        for (int keys : new int[] {1, 5, 3000}) {
            for (int seed = 0; seed < 40; seed++) {
                Random random = new Random(seed * 31L + keys);
                Part whole = new Part();
                List<Part> parts = new ArrayList<>();
                for (int p = 0; p <= seed % 5; p++) {
                    parts.add(new Part());
                }
                for (int b = 0; b < 25; b++) {
                    VectorBatch batch = batch(random, keys);
                    whole.fold(batch);
                    parts.get(random.nextInt(parts.size())).fold(batch);
                }
                Part merged = parts.get(0);
                parts.subList(1, parts.size()).forEach(merged::merge);
                assertEquals(whole.results(), merged.results(), keys + " keys, seed " + seed);
            }
        }
    }
}
