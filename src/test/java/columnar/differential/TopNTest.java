package columnar.differential;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.exec.row.RowScan;
import columnar.exec.row.RowTopN;
import columnar.exec.sort.SortKey;
import columnar.exec.vec.VectorScan;
import columnar.exec.vec.VectorTopN;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** TopN must equal a stable sort cut to n rows. */
class TopNTest {

    private static final int ROWS = 12_000;
    private static final int[] BATCH_SIZES = {1, 7, 64, 1000, 1024, 65536};
    private static final long[] LIMITS = {0, 1, 2, 10, 500, 5_000, ROWS - 1, ROWS, ROWS + 1, Long.MAX_VALUE};

    /** Few distinct values, so ties are everywhere. */
    private static final Schema SCHEMA = Schema.of(
            Field.of("r_id", DataType.INT32), Field.of("k", DataType.INT32), Field.of("n", DataType.INT64),
            Field.of("v", DataType.DOUBLE), Field.of("g", DataType.VARCHAR), Field.of("d", DataType.DATE));

    private static InMemoryTable table;

    @BeforeAll
    static void load() {
        try (DuckDbOracle oracle = DuckDbOracle.inMemory()) {
            table = SyntheticTables.create(oracle, "r", SCHEMA, ROWS, new Random(20261208L));
        }
    }

    private static void check(Plan source, List<SortKey> keys, long limit, ExecConfig config) {
        Engine engine = new Engine();
        List<List<Object>> all = engine.execute(source.sort(keys), config).rows();
        assertEquals(all.subList(0, (int) Math.min(limit, all.size())),
                engine.execute(source.sort(keys).limit(limit), config).rows(),
                config + " ORDER BY " + keys + " LIMIT " + limit);
    }

    private static List<SortKey> randomKeys(Random random) {
        List<String> columns = new ArrayList<>(List.of("k", "n", "v", "g", "d"));
        List<SortKey> keys = new ArrayList<>();
        for (int k = 1 + random.nextInt(3); k > 0; k--) {
            keys.add(new SortKey(columns.remove(random.nextInt(columns.size())),
                    random.nextBoolean(), random.nextBoolean()));
        }
        return keys;
    }

    @Test
    @DisplayName("200 random orders match sort plus limit, ties included")
    void matchesSortAndLimit() {
        Random random = new Random(7L);
        for (int trial = 0; trial < 200; trial++) {
            Plan source = Plan.scan(table);
            if (random.nextInt(3) == 0) {
                source = source.filter(Expr.col("k").binary(BinaryOp.LESS, Expr.lit((long) random.nextInt(60))));
            }
            ExecConfig config = ExecConfig.of(EngineKind.values()[trial % 3])
                    .batchSize(BATCH_SIZES[random.nextInt(BATCH_SIZES.length)]);
            check(source, randomKeys(random), LIMITS[trial % LIMITS.length], config);
        }
    }

    @Test
    @DisplayName("inputs already sorted, reversed or all tied match too")
    void adversarialOrders() {
        Plan ties = Plan.scan(table).filter(Expr.col("g").binary(BinaryOp.EQUAL, Expr.lit("ab")));
        for (EngineKind kind : EngineKind.values()) {
            for (long limit : LIMITS) {
                check(Plan.scan(table), List.of(SortKey.asc("r_id")), limit, ExecConfig.of(kind));
                check(Plan.scan(table), List.of(SortKey.desc("r_id")), limit, ExecConfig.of(kind));
                check(ties, List.of(SortKey.asc("g")), limit, ExecConfig.of(kind));
            }
        }
    }

    @Test
    @DisplayName("a NULL as the worst kept row matches too")
    void nullIsTheWorstKept() {
        for (EngineKind kind : EngineKind.values()) {
            for (String column : List.of("k", "n", "v", "g", "d")) {
                check(Plan.scan(table), List.of(SortKey.asc(column)), 11_400, ExecConfig.of(kind).batchSize(1));
                check(Plan.scan(table), List.of(SortKey.desc(column)), 11_400, ExecConfig.of(kind).batchSize(7));
            }
        }
    }

    @Test
    @DisplayName("an empty input gives nothing at any limit")
    void emptyInput() {
        Plan none = Plan.scan(table).filter(Expr.col("k").binary(BinaryOp.LESS, Expr.lit(-1L)));
        for (EngineKind kind : EngineKind.values()) {
            for (long limit : LIMITS) {
                check(none, List.of(SortKey.asc("v")), limit, ExecConfig.of(kind));
            }
        }
    }

    @Test
    @DisplayName("the planner picks TopN for a limit on a sort")
    void plannerPicksTopN() {
        Plan plan = Plan.scan(table).sort(SortKey.asc("v")).limit(3);
        assertInstanceOf(VectorTopN.class, new Engine().vectorPlan(plan, ExecConfig.vector()));
        assertInstanceOf(RowTopN.class, new Engine().rowPlan(plan, ExecConfig.rowTuned()));
        assertInstanceOf(RowTopN.class, new Engine().rowPlan(plan, ExecConfig.rowBoxed()));
    }

    @Test
    @DisplayName("bad arguments are refused")
    void refusesBadArguments() {
        List<SortKey> keys = List.of(SortKey.asc("v"));
        assertThrows(IllegalArgumentException.class, () -> new VectorTopN(new VectorScan(table), keys, -1, 64));
        assertThrows(IllegalArgumentException.class, () -> new VectorTopN(new VectorScan(table), keys, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new VectorTopN(new VectorScan(table), List.of(), 1, 64));
        assertThrows(IllegalArgumentException.class, () -> new RowTopN(new RowScan(table), keys, -1));
        assertThrows(IllegalArgumentException.class, () -> new RowTopN(new RowScan(table), List.of(), 1));
    }
}
