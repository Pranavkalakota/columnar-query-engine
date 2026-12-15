package columnar.plan.optimizer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import columnar.catalog.Catalog;
import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.sql.Binder;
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
    private static final Catalog CATALOG = new Catalog().register("t", T)
            .register("u", InMemoryTable.of(Schema.of(Field.of("u_id", DataType.INT64),
                    Field.of("u_n", DataType.INT64), Field.of("shared", DataType.INT64)), List.of()));
    private static final Expr K_ABOVE_5 = Expr.col("t_k").binary(BinaryOp.GREATER, Expr.lit(5));

    private static Plan pushed(String sql) {
        return new PredicatePushdown().apply(Binder.bind(sql, CATALOG).plan());
    }

    /** The first node of this type, searching probe sides first. */
    private static <P extends Plan> P find(Plan plan, Class<P> type) {
        if (type.isInstance(plan)) {
            return type.cast(plan);
        }
        for (Plan input : Plans.inputs(plan)) {
            P found = find(input, type);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String predicate(Plan plan) {
        return ((Plan.Filter) plan).predicate().toString();
    }

    @Test
    @DisplayName("each side of a join takes its own conjuncts; mixed ones stay above")
    void splitsAcrossJoin() {
        Plan plan = pushed("SELECT t_id FROM t, u WHERE t_id = u_id AND t_k > 1 AND u_n < 5 AND t_k < u_n AND t_k < 9");
        Plan.Filter above = find(plan, Plan.Filter.class);
        Plan.Join join = assertInstanceOf(Plan.Join.class, above.input());
        assertEquals("(t_k < u_n)", predicate(above));
        assertEquals("((t_k > 1) AND (t_k < 9))", predicate(find(join.probe(), Plan.Filter.class)));
        assertEquals("(u_n < 5)", predicate(find(join.build(), Plan.Filter.class)));
    }

    @Test
    @DisplayName("a renamed column is rewritten to the scan's own name")
    void throughProject() {
        Plan plan = pushed("SELECT t.shared FROM t, u WHERE t_id = u_id AND t.shared > 3 AND u.shared < 2");
        Plan.Join join = find(plan, Plan.Join.class);
        Plan.Filter probe = find(join.probe(), Plan.Filter.class);
        assertEquals("(shared > 3)", predicate(probe));
        assertInstanceOf(Plan.Scan.class, probe.input());
        assertEquals("(shared < 2)", predicate(find(join.build(), Plan.Filter.class)));
    }

    @Test
    @DisplayName("a group key conjunct goes below the aggregate; an aggregate output stays above")
    void aggregateOutputsStayAbove() {
        Plan plan = pushed("SELECT t_k, count(*) FROM t GROUP BY t_k HAVING count(*) > 1 AND t_k > 5");
        Plan.Filter having = find(plan, Plan.Filter.class);
        assertEquals("(#agg0 > 1)", predicate(having));
        Plan.Aggregation agg = assertInstanceOf(Plan.Aggregation.class, having.input());
        assertEquals("(t_k > 5)", predicate(agg.input()));
    }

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
