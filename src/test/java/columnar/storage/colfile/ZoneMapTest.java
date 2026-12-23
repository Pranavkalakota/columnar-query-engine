package columnar.storage.colfile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import columnar.exec.row.BatchRow;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.RowEvaluator;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.BooleanVector;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ZoneMapTest {

    private static final Schema SCHEMA = Schema.of(Field.of("i", DataType.INT32), Field.of("l", DataType.INT64),
            Field.of("d", DataType.DOUBLE), Field.of("s", DataType.VARCHAR), Field.of("dt", DataType.DATE),
            Field.of("b", DataType.BOOLEAN));
    private static final int GROUP = 50;
    private static final int ROWS = 23 * GROUP + 30;
    /** Code point order; UTF-16 puts the emoji before tilde. */
    private static final String[] STRINGS = {"", "a", "ab", "b", "z", "é", "中", "～",
        "😀", "𐍈"};
    private static final double[] ODD = {Double.NaN, -0.0, 0.0, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY};
    private static final long[] EXTREMES = {Long.MIN_VALUE, Long.MAX_VALUE, (1L << 53) + 1, -(1L << 53) - 1};
    private static final BinaryOp[] COMPARISONS = {BinaryOp.EQUAL, BinaryOp.NOT_EQUAL, BinaryOp.LESS,
        BinaryOp.LESS_OR_EQUAL, BinaryOp.GREATER, BinaryOp.GREATER_OR_EQUAL};

    @TempDir
    Path dir;

    /** Per column and group: narrow, constant or wide; NULLs vary. */
    private static VectorBatch data(Random random) {
        VectorBatch batch = VectorBatch.allocate(SCHEMA, ROWS);
        int[][] modes = new int[ROWS / GROUP + 1][SCHEMA.size() * 2];
        for (int[] group : modes) {
            for (int k = 0; k < group.length; k++) {
                group[k] = random.nextInt(4);
            }
        }
        for (int r = 0; r < ROWS; r++) {
            int g = r / GROUP;
            int[] m = modes[g];
            int k = m[0] == 1 ? 3 : m[0] == 0 ? random.nextInt(4) : random.nextInt(1000);
            ((IntVector) batch.column(0)).set(r, g * 10 + k - 100);
            long big = m[2] == 3 ? EXTREMES[random.nextInt(EXTREMES.length)] : g * 1_000_000_000_000L + k;
            ((LongVector) batch.column(1)).set(r, big);
            double x = m[4] == 3 ? ODD[random.nextInt(ODD.length)] : g * 2.5 + k / 4.0;
            ((DoubleVector) batch.column(2)).set(r, x);
            int window = m[6] == 3 ? STRINGS.length : 2;
            ((StringVector) batch.column(3)).append(STRINGS[Math.min(STRINGS.length - 1, g % 8 + random.nextInt(window))]);
            ((IntVector) batch.column(4)).set(r, 18_000 + g * 30 + (m[8] == 1 ? 0 : random.nextInt(m[8] == 0 ? 5 : 900)));
            ((BooleanVector) batch.column(5)).set(r, m[10] == 3 ? random.nextBoolean() : m[10] % 2 == 0);
            for (int c = 0; c < SCHEMA.size(); c++) {
                int nullMode = m[c * 2 + 1];
                boolean one = nullMode == 1 && r % GROUP == g;
                if (one || nullMode == 3 && g % 3 == 0 || nullMode == 2 && random.nextInt(5) == 0) {
                    batch.column(c).setNull(r);
                }
            }
        }
        batch.setRowCount(ROWS);
        return batch;
    }

    /** Near the data, at extremes, or another numeric type. */
    private static Expr.Literal literal(DataType type, Random random) {
        if (random.nextInt(25) == 0) {
            return Expr.nul(type);
        }
        int k = random.nextInt(2400) - 200;
        return switch (type) {
            case INT32 -> random.nextBoolean() ? new Expr.Literal(k / 10, DataType.INT32)
                    : random.nextBoolean() ? Expr.lit((long) k / 10) : Expr.lit(k / 10 + 0.5);
            case INT64 -> random.nextInt(4) == 0 ? Expr.lit((double) EXTREMES[random.nextInt(EXTREMES.length)])
                    : Expr.lit(random.nextInt(4) == 0 ? EXTREMES[random.nextInt(EXTREMES.length)]
                    : (k / 10) * 1_000_000_000_000L + random.nextInt(5) - 1);
            case DOUBLE -> random.nextInt(4) == 0 ? Expr.lit(ODD[random.nextInt(ODD.length)])
                    : random.nextBoolean() ? Expr.lit((long) k / 40) : Expr.lit(k / 40.0);
            case VARCHAR -> Expr.lit(STRINGS[random.nextInt(STRINGS.length)]);
            case DATE -> new Expr.Literal(18_000 + k / 2, DataType.DATE);
            case BOOLEAN -> Expr.lit(random.nextBoolean());
            case DECIMAL -> new Expr.Literal(java.math.BigDecimal.valueOf(k, random.nextInt(3)), DataType.DECIMAL);
        };
    }

    private static Expr predicate(Random random, int depth) {
        int pick = random.nextInt(depth >= 3 ? 6 : 10);
        Field f = SCHEMA.field(random.nextInt(SCHEMA.size()));
        Expr col = Expr.col(f.name());
        Expr lit = literal(f.type(), random);
        BinaryOp op = COMPARISONS[random.nextInt(COMPARISONS.length)];
        return switch (pick) {
            case 0, 1, 2 -> random.nextBoolean() ? col.binary(op, lit) : lit.binary(op, col);
            case 3 -> random.nextBoolean() ? col.isNull() : col.isNotNull();
            case 4 -> random.nextBoolean() ? Expr.col("b") : Expr.lit(random.nextBoolean());
            case 5 -> random.nextBoolean() ? Expr.col("i").binary(op, Expr.col("d"))
                    : Expr.col("i").binary(BinaryOp.ADD, Expr.lit(1L)).binary(op, literal(DataType.INT64, random));
            case 6 -> Expr.not(predicate(random, depth + 1));
            case 7 -> predicate(random, depth + 1).isNull();
            case 8 -> predicate(random, depth + 1).binary(BinaryOp.AND, predicate(random, depth + 1));
            default -> predicate(random, depth + 1).binary(BinaryOp.OR, predicate(random, depth + 1));
        };
    }

    @Test
    @DisplayName("for 10,000 random predicates, no pruned row group ever holds a match")
    void pruningIsConservative() throws IOException {
        Random random = new Random(20261206L);
        Path file = dir.resolve("t.cqf");
        ColFileWriter.write(file, SCHEMA, List.of(data(random)), GROUP);
        List<VectorBatch> groups = new ArrayList<>();
        List<ChunkStats[]> stats = new ArrayList<>();
        try (ColFileReader reader = ColFileReader.open(file)) {
            for (int g = 0; g < reader.rowGroupCount(); g++) {
                groups.add(reader.read(g, SCHEMA.names()));
                ChunkStats[] s = new ChunkStats[SCHEMA.size()];
                for (int c = 0; c < s.length; c++) {
                    s[c] = reader.chunk(g, c).stats();
                }
                stats.add(s);
            }
        }
        long pruned = 0;
        long matchedRows = 0;
        for (int trial = 0; trial < 10_000; trial++) {
            Expr p = predicate(random, 0);
            RowEvaluator evaluator = new RowEvaluator(p, SCHEMA);
            List<Integer> all = new ArrayList<>();
            List<Integer> kept = new ArrayList<>();
            for (int g = 0; g < groups.size(); g++) {
                ChunkStats[] s = stats.get(g);
                boolean may = ZoneMaps.mayMatch(p, SCHEMA, c -> s[c], groups.get(g).rowCount());
                BatchRow row = new BatchRow(groups.get(g));
                for (int r = 0; r < groups.get(g).rowCount(); r++) {
                    row.position(r);
                    if (Boolean.TRUE.equals(evaluator.evaluate(row))) {
                        if (!may) {
                            fail("trial " + trial + " pruned group " + g + " row " + r + " matching " + p);
                        }
                        all.add(g * GROUP + r);
                        if (may) {
                            kept.add(g * GROUP + r);
                        }
                    }
                }
                pruned += may ? 0 : 1;
            }
            assertEquals(all, kept, "pruning changed the result of " + p);
            matchedRows += all.size();
        }
        assertEquals(24, groups.size(), "23 full groups and a partial one");
        assertTrue(pruned > 70_000, "pruning must actually skip groups, skipped " + pruned);
        assertTrue(matchedRows > 4_000_000, "predicates must match rows, matched " + matchedRows);
    }

    @Test
    @DisplayName("a chunk with no statistics is never skipped while any row matches")
    void unknownStatsNeverPrune() {
        Random random = new Random(20261217L);
        VectorBatch batch = data(random);
        BatchRow row = new BatchRow(batch);
        for (int trial = 0; trial < 2_000; trial++) {
            Expr p = predicate(random, 0);
            RowEvaluator evaluator = new RowEvaluator(p, SCHEMA);
            boolean matches = false;
            for (int r = 0; r < batch.rowCount() && !matches; r++) {
                row.position(r);
                matches = Boolean.TRUE.equals(evaluator.evaluate(row));
            }
            assertTrue(!matches || ZoneMaps.mayMatch(p, SCHEMA, c -> null, batch.rowCount()), p.toString());
        }
    }
}
