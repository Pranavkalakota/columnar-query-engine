package columnar.storage.parquet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import columnar.exec.row.BatchRow;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.RowEvaluator;
import columnar.storage.colfile.ChunkStats;
import columnar.storage.colfile.ZoneMaps;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParquetStatsTest {

    private static final BinaryOp[] OPS = {BinaryOp.EQUAL, BinaryOp.NOT_EQUAL, BinaryOp.LESS,
        BinaryOp.LESS_OR_EQUAL, BinaryOp.GREATER, BinaryOp.GREATER_OR_EQUAL};
    private static final String DATA = "SELECT range AS i, CASE WHEN range % 13 = 0 THEN NULL WHEN range % 17 = 0"
            + " THEN 'NaN'::DOUBLE WHEN range % 19 = 0 THEN -0.0 ELSE (range % 997) / 8.0 - 50 END AS d,"
            + " CASE WHEN range % 11 = 0 THEN NULL ELSE chr((65 + (range // 900) % 60)::INTEGER) || chr((19968 + range % 9)::INTEGER) END AS s,"
            + " DATE '1990-01-01' + (range // 40)::INTEGER AS dt, CASE WHEN range < 30000 THEN NULL ELSE range % 3 = 0 END AS b,"
            + " (range % 50)::REAL - 25.5 AS f, CASE WHEN range % 19 = 0 THEN -0.0 WHEN range % 23 = 0 THEN 0.0"
            + " ELSE (range // 4096) * 3.5 - 20 + (range % 7) / 2.0 END AS z FROM range(60000)";

    @TempDir
    Path dir;

    @Test
    @DisplayName("for 10,000 random predicates, no skipped row group holds a match, strings included")
    void skippingIsConservative() throws IOException {
        List<VectorBatch> groups = new ArrayList<>();
        List<ChunkStats[]> stats = new ArrayList<>();
        Schema schema;
        int known = 0;
        try (DuckParquet duck = new DuckParquet(dir);
                ParquetReader reader = ParquetReader.open(duck.write("z", DATA, ", ROW_GROUP_SIZE 4096"))) {
            schema = reader.schema();
            for (int g = 0; g < reader.rowGroupCount(); g++) {
                groups.add(reader.read(g, schema.names()));
                ChunkStats[] s = new ChunkStats[schema.size()];
                for (int c = 0; c < s.length; c++) {
                    s[c] = reader.stats(g, c);
                    known += s[c] == null ? 0 : 1;
                }
                stats.add(s);
            }
        }
        assertEquals(6 * groups.size(), known, "every chunk but the NaN-holding doubles has statistics");
        Random random = new Random(20261217L);
        long skipped = 0;
        for (int trial = 0; trial < 10_000; trial++) {
            Expr p = predicate(random, schema, groups, 0);
            RowEvaluator evaluator = new RowEvaluator(p, schema);
            for (int g = 0; g < groups.size(); g++) {
                ChunkStats[] s = stats.get(g);
                if (ZoneMaps.mayMatch(p, schema, c -> s[c], groups.get(g).rowCount())) {
                    continue;
                }
                skipped++;
                BatchRow row = new BatchRow(groups.get(g));
                for (int r = 0; r < groups.get(g).rowCount(); r++) {
                    row.position(r);
                    if (Boolean.TRUE.equals(evaluator.evaluate(row))) {
                        fail("trial " + trial + " skipped group " + g + ", whose row " + r + " matches " + p);
                    }
                }
            }
        }
        assertTrue(skipped > 20_000, "statistics must actually skip groups, skipped " + skipped);
    }

    /** Comparisons against values drawn from the data itself. */
    private static Expr predicate(Random random, Schema schema, List<VectorBatch> groups, int depth) {
        int pick = random.nextInt(depth >= 2 ? 4 : 7);
        int c = random.nextInt(schema.size());
        Expr col = Expr.col(schema.field(c).name());
        VectorBatch g = groups.get(random.nextInt(groups.size()));
        Object v = g.column(c).valueAt(random.nextInt(g.rowCount()));
        Expr lit = v == null ? Expr.nul(schema.type(c)) : switch (schema.type(c)) {
            case INT64 -> Expr.lit((Long) v + random.nextInt(3) - 1);
            case DOUBLE -> Expr.lit((Double) v);
            case VARCHAR -> Expr.lit(random.nextInt(4) == 0 ? ((String) v).substring(0, 1) : (String) v);
            case DATE -> Expr.date(v.toString());
            case BOOLEAN -> Expr.lit((Boolean) v);
            default -> Expr.lit(0);
        };
        BinaryOp op = OPS[random.nextInt(OPS.length)];
        return switch (pick) {
            case 0, 1, 2 -> schema.type(c) == columnar.types.DataType.BOOLEAN ? col : col.binary(op, lit);
            case 3 -> random.nextBoolean() ? col.isNull() : col.isNotNull();
            case 4 -> Expr.not(predicate(random, schema, groups, depth + 1));
            case 5 -> predicate(random, schema, groups, depth + 1).binary(BinaryOp.AND,
                    predicate(random, schema, groups, depth + 1));
            default -> predicate(random, schema, groups, depth + 1).binary(BinaryOp.OR,
                    predicate(random, schema, groups, depth + 1));
        };
    }

    private static TStruct stats(Object... idValue) {
        java.util.Map<Integer, Object> m = new java.util.HashMap<>();
        for (int i = 0; i < idValue.length; i += 2) {
            Object v = idValue[i + 1];
            m.put((Integer) idValue[i], v instanceof String str ? str.getBytes(StandardCharsets.UTF_8) : v);
        }
        return new TStruct(m);
    }

    private static byte[] le(double d) {
        return java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putDouble(d).array();
    }

    private static byte[] le(long v) {
        return java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(v).array();
    }

    @Test
    @DisplayName("statistics map to zone maps only where they are trustworthy")
    void mapping() {
        assertEquals(new ChunkStats(2, false, "a", "q"),
                ParquetStats.of(stats(3, 2L, 6, "a", 5, "q", 2, "zz", 1, "zz"), ParquetSchema.BYTE_ARRAY, 10));
        assertNull(ParquetStats.of(stats(3, 2L, 2, "a", 1, "q"), ParquetSchema.BYTE_ARRAY, 10),
                "old string min/max used signed byte order");
        assertEquals(new ChunkStats(0, true, -1.5, 2.0),
                ParquetStats.of(stats(3, 0L, 2, le(-1.5), 1, le(2.0)), ParquetSchema.DOUBLE, 10),
                "writers leave NaN out of min/max, so it may be present");
        assertNull(ParquetStats.of(stats(6, "a", 5, "q"), ParquetSchema.BYTE_ARRAY, 10), "no null count");
        assertNull(ParquetStats.of(stats(3, 0L, 6, new byte[] {(byte) 0xe4, (byte) 0xb8}, 5, "z"),
                ParquetSchema.BYTE_ARRAY, 10), "a bound cut mid-character");
        assertNull(ParquetStats.of(stats(3, 0L, 6, new byte[3], 5, new byte[3]), ParquetSchema.INT32, 10));
        assertEquals(new ChunkStats(0, false, 4L, 9L), ParquetStats.of(stats(3, 0L, 6, le(4L), 2, le(4L), 1, le(9L)),
                ParquetSchema.INT64, 10), "min_value without max_value falls back to the old pair");
        assertEquals(new ChunkStats(10, false, null, null), ParquetStats.of(stats(3, 10L), ParquetSchema.INT64, 10));
        assertNull(ParquetStats.of(stats(3, 9L), ParquetSchema.INT64, 10));
    }
}
