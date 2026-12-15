package columnar.plan.optimizer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.exec.agg.Aggregate;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BuildSideTest {

    private static final InMemoryTable BIG = table("b", 3_000, 7);
    private static final InMemoryTable SMALL = table("s", 200, 3);

    /** Columns name_k and name_v, with k cycling through mod. */
    private static InMemoryTable table(String name, int rows, int mod) {
        Schema schema = Schema.of(Field.of(name + "_k", DataType.INT64), Field.of(name + "_v", DataType.INT64));
        VectorBatch batch = VectorBatch.allocate(schema, rows);
        for (int r = 0; r < rows; r++) {
            ((LongVector) batch.column(0)).set(r, r % mod);
            ((LongVector) batch.column(1)).set(r, r);
        }
        batch.setRowCount(rows);
        return InMemoryTable.of(schema, List.of(batch));
    }

    private static Plan join(InMemoryTable probe, InMemoryTable build) {
        String p = probe.schema().names().get(0);
        String b = build.schema().names().get(0);
        return Plan.scan(probe).join(Plan.scan(build), List.of(p), List.of(b));
    }

    @Test
    @DisplayName("a bigger build side is swapped, keeping the column order")
    void swapsBiggerBuild() {
        Plan plan = join(SMALL, BIG);
        Plan.Project out = assertInstanceOf(Plan.Project.class, new BuildSide().apply(plan));
        Plan.Join swapped = assertInstanceOf(Plan.Join.class, out.input());
        assertEquals(Plan.scan(SMALL), swapped.build());
        assertEquals(List.of("b_k"), swapped.probeKeys());
        assertEquals(plan.schema().names(), out.schema().names());
        Plan kept = join(BIG, SMALL);
        assertEquals(kept, new BuildSide().apply(kept));
    }

    @Test
    @DisplayName("filters shrink a side's estimate, which can flip the choice")
    void filtersCount() {
        Plan filtered = Plan.scan(BIG).filter(Expr.col("b_v").binary(BinaryOp.EQUAL, Expr.lit(5)))
                .filter(Expr.col("b_k").binary(BinaryOp.EQUAL, Expr.lit(5)));
        assertEquals(30, Estimates.rows(filtered));
        Plan plan = filtered.join(Plan.scan(SMALL), List.of("b_k"), List.of("s_k"));
        Plan.Join swapped = (Plan.Join) ((Plan.Project) new BuildSide().apply(plan)).input();
        assertEquals(filtered, swapped.build());
    }

    @Test
    @DisplayName("swapping sides never changes the rows, on any engine")
    void sameRows() {
        Plan plan = join(SMALL, BIG).aggregate(List.of("s_v"), List.of(Aggregate.sum(Expr.col("b_v"), "t")));
        Comparator<List<Object>> byKey = Comparator.comparing(r -> (Long) r.get(0));
        for (EngineKind kind : EngineKind.values()) {
            ExecConfig on = ExecConfig.of(kind).batchSize(64);
            List<List<Object>> swapped = new Engine().execute(plan, on).rows().stream().sorted(byKey).toList();
            List<List<Object>> kept = new Engine().execute(plan, on.rule("buildside", false)).rows().stream()
                    .sorted(byKey).toList();
            assertEquals(200, swapped.size());
            assertEquals(kept, swapped);
        }
    }
}
