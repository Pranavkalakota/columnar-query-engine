package columnar.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BinderTest {

    private static final Catalog CATALOG = new Catalog()
            .register("t", InMemoryTable.of(Schema.of(Field.of("t_id", DataType.INT64), Field.of("t_k", DataType.INT32),
                    Field.of("t_g", DataType.VARCHAR), Field.of("shared", DataType.INT64)), List.of()))
            .register("U", InMemoryTable.of(Schema.of(Field.of("u_id", DataType.INT64), Field.of("u_n", DataType.INT64),
                    Field.of("shared", DataType.INT64)), List.of()));

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "SELECT 1 FROM nope|1|15|unknown table 'nope'",
        "SELECT nope FROM t|1|8|unknown column 'nope'",
        "SELECT t.nope FROM t|1|8|unknown column 't.nope'",
        "SELECT x.t_id FROM t|1|8|unknown table 'x'",
        "SELECT t.t_id FROM t AS a|1|8|unknown table 't'",
        "SELECT x.* FROM t|1|8|unknown table 'x'",
        "SELECT shared FROM t, u WHERE t_id = u_id|1|8|ambiguous column 'shared': it is in t and u",
        "SELECT t_id FROM t a, t b WHERE a.t_k = b.t_k|1|8|ambiguous column 't_id': it is in a and b",
        "SELECT 1 FROM t, t|1|18|table name 't' is used twice; give one an alias",
        "SELECT t_g + 1 FROM t|1|12|type mismatch: no common type for VARCHAR and INT64",
        "SELECT 1 FROM t WHERE t_k = 'a'|1|27|type mismatch: cannot compare INT32 with VARCHAR",
        "SELECT 1 FROM t WHERE t_k|1|23|WHERE needs a boolean condition, got INT32",
        "SELECT 1 FROM t WHERE sum(t_k) > 1|1|23|aggregate function SUM is not allowed in WHERE",
        "SELECT 1 FROM t JOIN u ON count(*) = 1|1|27|aggregate function COUNT is not allowed in WHERE",
        "SELECT t_g, count(*) FROM t|1|8|column 't_g' must appear in GROUP BY or in an aggregate function",
        "SELECT t_g, t_k FROM t GROUP BY t_g|1|13|column 't_k' must appear in GROUP BY or in an aggregate function",
        "SELECT t_k + 1 FROM t GROUP BY t_k + 2|1|8|column 't_k' must appear in GROUP BY or in an aggregate function",
        "SELECT t_g FROM t GROUP BY t_g HAVING t_k > 1|1|39|column 't_k' must appear in GROUP BY or in an aggregate function",
        "SELECT t_g FROM t GROUP BY t_g ORDER BY t_k|1|41|column 't_k' must appear in GROUP BY or in an aggregate function",
        "SELECT count(*) FROM t GROUP BY sum(t_k)|1|33|aggregate functions are not allowed in GROUP BY",
        "SELECT sum(sum(t_k)) FROM t|1|12|aggregate functions cannot be nested",
        "SELECT count(DISTINCT t_k) FROM t|1|8|COUNT(DISTINCT ...) is not supported",
        "SELECT sum(t_k, t_id) FROM t|1|8|SUM takes one argument, got 2",
        "SELECT sum(*) FROM t|1|12|* is only allowed in COUNT(*)",
        "SELECT sum(t_g) FROM t|1|8|type mismatch: SUM is not defined for VARCHAR",
        "SELECT lower(t_g) FROM t|1|8|unknown function LOWER",
        "SELECT 1 FROM t, u|1|18|no equality condition joins 'u' to the tables before it; cross joins are not supported",
        "SELECT 1 FROM t, u WHERE t_id < u_id|1|18|no equality condition joins 'u' to the tables before it; cross joins are not supported",
        "SELECT 1 FROM t, u WHERE t_k = u_n|1|30|join keys t_k (INT32) and u_n (INT64) have different types",
        "SELECT 1 FROM t LEFT JOIN u ON t_k < 5|1|36|a LEFT JOIN's ON can only equate its table's columns with earlier tables' or test its own columns",
        "SELECT 1 FROM t LEFT JOIN u ON t_id = u_n AND t_k < u_n|1|51|a LEFT JOIN's ON can only equate its table's columns with earlier tables' or test its own columns",
        "SELECT 1 FROM t LEFT JOIN u ON u_n > 5|1|27|LEFT JOIN 'u' needs an equality with the tables before it",
        "SELECT 1 FROM t LEFT JOIN u ON t_k = u_n|1|36|join keys t_k (INT32) and u_n (INT64) have different types",
        "SELECT t_id FROM t ORDER BY 2|1|29|ORDER BY position 2 is not in the select list",
        "SELECT t_id FROM t GROUP BY 0|1|29|GROUP BY position 0 is not in the select list",
        "SELECT t_id FROM t HAVING t_id > 1|1|27|column 't_id' must appear in GROUP BY or in an aggregate function",
        "SELECT DISTINCT t_g FROM t ORDER BY t_k|1|37|with SELECT DISTINCT, ORDER BY must use the select list",
        "SELECT CAST(t_k AS DOUBLE) FROM t|1|8|cannot CAST INT32 to DOUBLE here; only constants convert",
        "SELECT CAST(1 AS DECIMAL) FROM t|1|8|unknown type DECIMAL",
        "SELECT 1 FROM t WHERE t_g LIKE t_g|1|32|LIKE needs a constant string pattern",
        "SELECT * + 1 FROM t|1|10|expected FROM, found '+'",
        "SELECT t_id FROM t WHERE * = 1|1|26|expected an expression, found '*'",
    })
    @DisplayName("binder errors say what is wrong and point at it")
    void errors(String sql, int line, int column, String message) {
        SqlException e = assertThrows(SqlException.class, () -> Binder.bind(sql, CATALOG));
        assertEquals("line " + line + ", column " + column + ": " + message, e.getMessage());
    }

    @Test
    @DisplayName("EXPLAIN is carried through; names resolve whatever their case")
    void explainAndCase() {
        assertEquals(true, Binder.bind("EXPLAIN SELECT T_ID FROM T", CATALOG).explain());
        assertEquals(false, Binder.bind("select u.U_ID from u", CATALOG).explain());
        assertEquals(List.of("T_ID", "x", "count_star()", "sum(t_k)", "col5"), Binder.bind(
                "SELECT T_ID, t_k AS x, count(*), sum(t_k), max(t_k) + 1 FROM t GROUP BY t_id, t_k", CATALOG)
                .plan().schema().names());
        assertEquals(List.of("t_id", "u_id", "shared", "shared"), Binder.bind(
                "SELECT t_id, u_id, t.shared, u.shared FROM t, u WHERE t_id = u_id", CATALOG).plan().schema().names());
        assertEquals(List.of("t_id", "t_k", "t_g", "t.shared", "u_id", "u_n", "u.shared"), Binder.bind(
                "SELECT * FROM t JOIN u ON t_id = u_id", CATALOG).plan().schema().names());
    }

    @Test
    @DisplayName("equalities become join keys; every other condition waits above the join")
    void leavesFiltersAboveJoins() {
        Plan plan = Binder.bind("SELECT t_id FROM t, u WHERE t_id = u_id AND t_k > 1 AND u_n < 5 AND t_k < u_n AND t_k < 9",
                CATALOG).plan();
        while (!(plan instanceof Plan.Filter f && f.input() instanceof Plan.Join)) {
            plan = ((Plan.Project) plan).input();
        }
        Plan.Join join = (Plan.Join) ((Plan.Filter) plan).input();
        assertEquals("((((t_k > 1) AND (u_n < 5)) AND (t_k < u_n)) AND (t_k < 9))",
                ((Plan.Filter) plan).predicate().toString());
        assertEquals(List.of("t_id"), join.probeKeys());
        assertEquals(List.of("u_id"), join.buildKeys());
    }
}
