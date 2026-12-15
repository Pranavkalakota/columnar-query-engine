package columnar.plan.optimizer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PredicatePushdownTest {

    private static final InMemoryTable T = InMemoryTable.of(Schema.of(Field.of("t_id", DataType.INT64),
            Field.of("t_k", DataType.INT32), Field.of("shared", DataType.INT64)), List.of());
    private static final Expr K_ABOVE_5 = Expr.col("t_k").binary(BinaryOp.GREATER, Expr.lit(5));

    @Test
    @DisplayName("nothing crosses an ungrouped aggregate, which always yields one row")
    void ungroupedAggregateBlocks() {
        Plan agg = Plan.scan(T).aggregate(List.of(), List.of(Aggregate.countStar("n")));
        Plan plan = agg.filter(Expr.lit(false));
        assertEquals(plan, new PredicatePushdown().apply(plan));
    }

    @Test
    @DisplayName("a limit counts rows, so filters stay above it; a sort lets them through")
    void limitBlocksSortPasses() {
        Plan limited = Plan.scan(T).limit(10).filter(K_ABOVE_5);
        assertEquals(limited, new PredicatePushdown().apply(limited));
        Plan sorted = Plan.scan(T).sort(new SortKey("t_id", false, false)).filter(K_ABOVE_5);
        Plan.Sort sort = assertInstanceOf(Plan.Sort.class, new PredicatePushdown().apply(sorted));
        assertEquals(Plan.scan(T).filter(K_ABOVE_5), sort.input());
    }
}
