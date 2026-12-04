package columnar.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PlanTest {

    private static final InMemoryTable TABLE = InMemoryTable.of(
            Schema.of(Field.of("a", DataType.INT64), Field.of("b", DataType.DOUBLE)), List.of());

    @Test
    @DisplayName("each builder call wraps the plan it was called on")
    void buildsATree() {
        Expr predicate = Expr.col("b").binary(BinaryOp.LESS, Expr.lit(1.0));
        Plan plan = Plan.scan(TABLE).filter(predicate).sort(SortKey.asc("a")).limit(5);
        Plan.Limit limit = assertInstanceOf(Plan.Limit.class, plan);
        assertEquals(5, limit.count());
        Plan.Sort sort = assertInstanceOf(Plan.Sort.class, limit.input());
        Plan.Filter filter = assertInstanceOf(Plan.Filter.class, sort.input());
        assertSame(predicate, filter.predicate());
        assertSame(TABLE, assertInstanceOf(Plan.Scan.class, filter.input()).table());
    }

    @Test
    @DisplayName("a scan with columns is a scan under a column-only projection")
    void scanWithColumns() {
        Plan.Project project = assertInstanceOf(Plan.Project.class, Plan.scan(TABLE, "b"));
        assertEquals(List.of("b"), project.names());
        assertTrue(project.onlyColumns());
        assertInstanceOf(Plan.Scan.class, project.input());
        assertInstanceOf(Plan.Scan.class, Plan.scan(TABLE));
        Plan computed = Plan.scan(TABLE).project(List.of("x"),
                List.of(Expr.col("b").binary(BinaryOp.MULTIPLY, Expr.lit(2.0))));
        assertFalse(((Plan.Project) computed).onlyColumns());
    }

    @Test
    @DisplayName("the joined plan is the probe side and the argument is the build side")
    void joinSides() {
        Plan build = Plan.scan(TABLE);
        Plan.HashJoin join = assertInstanceOf(Plan.HashJoin.class, Plan.scan(TABLE).join(build, "a", "a"));
        assertSame(build, join.build());
        assertEquals(List.of("a"), join.probeKeys());
    }

    @Test
    @DisplayName("malformed nodes are refused when the plan is built")
    void validates() {
        Plan scan = Plan.scan(TABLE);
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(null));
        assertThrows(IllegalArgumentException.class, () -> scan.limit(-1));
        assertThrows(IllegalArgumentException.class, () -> scan.sort(List.of()));
        assertThrows(IllegalArgumentException.class, () -> scan.aggregate(List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> scan.project(List.of("x", "y"), List.of(Expr.col("a"))));
        assertThrows(IllegalArgumentException.class, () -> scan.join(scan, List.of("a"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> scan.filter(null));
        scan.aggregate(List.of("a"), List.of(Aggregate.countStar("n")));
    }
}
