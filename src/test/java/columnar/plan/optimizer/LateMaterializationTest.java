package columnar.plan.optimizer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import columnar.catalog.Catalog;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LateMaterializationTest {

    private static final InMemoryTable T = InMemoryTable.of(Schema.of(Field.of("t_id", DataType.INT64),
            Field.of("t_k", DataType.INT32), Field.of("t_g", DataType.VARCHAR), Field.of("t_v", DataType.DOUBLE)),
            List.of());
    private static final InMemoryTable U = InMemoryTable.of(Schema.of(Field.of("u_id", DataType.INT64),
            Field.of("u_s", DataType.VARCHAR), Field.of("u_w", DataType.DOUBLE)), List.of());
    private static final InMemoryTable U2 = InMemoryTable.of(Schema.of(Field.of("v_id", DataType.INT64),
            Field.of("v_n", DataType.INT32)), List.of());
    private static final Catalog CATALOG = new Catalog().register("t", T).register("u", U);

    private static Plan optimize(String sql, Set<String> off) {
        return Optimizer.optimize(Binder.bind(sql, CATALOG).plan(), off);
    }

    /** The columns each join side hands up. */
    private static List<List<String>> copied(Plan plan) {
        List<List<String>> out = new ArrayList<>();
        collect(plan, out);
        return out;
    }

    private static void collect(Plan plan, List<List<String>> out) {
        switch (plan) {
            case Plan.Join j -> {
                out.add(j.probe().schema().names());
                out.add(j.build().schema().names());
            }
            default -> { }
        }
        Plans.inputs(plan).forEach(p -> collect(p, out));
    }

    @Test
    @DisplayName("a column only a filter reads never reaches the join")
    void filterOnlyColumns() {
        String sql = "SELECT u_s FROM t JOIN u ON t_id = u_id WHERE t_k > 1 AND u_w < 2";
        assertEquals(List.of(List.of("t_id", "t_k"), List.of("u_id", "u_s", "u_w")), copied(optimize(sql, Set.of("late"))));
        assertEquals(List.of(List.of("t_id"), List.of("u_id", "u_s")), copied(optimize(sql, Set.of())));
    }

    @Test
    @DisplayName("an inner join's unread keys are dropped before the outer join")
    void nestedJoinKeys() {
        Plan inner = new Plan.Join(new Plan.Scan(T, List.of()), new Plan.Scan(U, List.of()), List.of("t_k"),
                List.of("u_w"));
        Plan outer = new Plan.Join(inner, new Plan.Scan(U2, List.of()), List.of("t_id"), List.of("v_id"));
        Plan top = new Plan.Project(outer, List.of("u_s"), List.of(Expr.col("u_s")));
        Plan.Join late = (Plan.Join) ((Plan.Project) new LateMaterialization().apply(top)).input();
        assertEquals(List.of("t_id", "u_s"), late.probe().schema().names());
        assertEquals(List.of("v_id"), late.build().schema().names());
        Plan.Join below = (Plan.Join) ((Plan.Project) late.probe()).input();
        assertEquals(List.of("t_id", "t_k"), below.probe().schema().names());
        assertEquals(List.of("u_s", "u_w"), below.build().schema().names());
    }

    @Test
    @DisplayName("a left join's ON filter column stays below the build side")
    void leftJoinBuildSide() {
        String sql = "SELECT t_id, count(u_id) FROM t LEFT JOIN u ON t_id = u_id AND u_s LIKE 'a%' GROUP BY t_id";
        assertEquals(List.of(List.of("t_id"), List.of("u_id")), copied(optimize(sql, Set.of())));
    }

    @Test
    @DisplayName("a plan with nothing to drop is left alone")
    void nothingToDrop() {
        for (String sql : List.of("SELECT t_id, u_s FROM t JOIN u ON t_id = u_id", "SELECT t_g, sum(t_v) FROM t WHERE t_k = 1 GROUP BY t_g")) {
            assertEquals(optimize(sql, Set.of("late")), optimize(sql, Set.of()), sql);
        }
    }
}
