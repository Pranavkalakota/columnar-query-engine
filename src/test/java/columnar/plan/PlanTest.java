package columnar.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    private static final InMemoryTable T = InMemoryTable.of(Schema.of(
            Field.of("k", DataType.INT64), Field.of("day", DataType.DATE), Field.of("v", DataType.DOUBLE)), List.of());
    private static final InMemoryTable U = InMemoryTable.of(Schema.of(
            Field.of("uk", DataType.INT64), Field.of("name", DataType.VARCHAR)), List.of());

    @Test
    @DisplayName("each node reports the schema it produces")
    void schemas() {
        assertEquals(List.of("v", "k"), Plan.scan(T, "v", "k").schema().names());
        Plan grouped = Plan.scan(T).aggregate(List.of("day"),
                List.of(Aggregate.sum(Expr.col("v"), "total"), Aggregate.countStar("n")));
        assertEquals(List.of("day", "total", "n"), grouped.schema().names());
        assertEquals(DataType.DOUBLE, grouped.schema().type(1));
        assertEquals(DataType.INT64, grouped.schema().type(2));
        Plan joined = Plan.scan(T).join(Plan.scan(U), List.of("k"), List.of("uk"));
        assertEquals(List.of("k", "day", "v", "uk", "name"), joined.schema().names());
        Plan projected = Plan.scan(T).project(List.of("twice"),
                List.of(Expr.col("v").binary(BinaryOp.MULTIPLY, Expr.lit(2.0))));
        assertEquals(DataType.DOUBLE, projected.schema().type(0));
    }

    @Test
    @DisplayName("the plan join is called on probes; its argument is built")
    void joinSides() {
        Plan probe = Plan.scan(T);
        Plan build = Plan.scan(U);
        Plan.Join join = (Plan.Join) probe.join(build, List.of("k"), List.of("uk"));
        assertSame(probe, join.probe());
        assertSame(build, join.build());
        Plan.Project picked = (Plan.Project) Plan.scan(T).select("v", "k");
        assertEquals(List.of("v", "k"), picked.names());
    }

    @Test
    @DisplayName("mistakes fail while the plan is built, not while it runs")
    void failsEarly() {
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(T, "missing"));
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(T).filter(Expr.col("v")));
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(T).sort(SortKey.asc("missing")));
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(T).sort());
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(T).limit(-1));
        assertThrows(IllegalArgumentException.class,
                () -> Plan.scan(T).join(Plan.scan(U), List.of("k"), List.of("missing")));
        assertThrows(IllegalArgumentException.class,
                () -> Plan.scan(T).join(Plan.scan(U), List.of("k"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> Plan.scan(T).aggregate(List.of("k"), List.of()));
    }
}
