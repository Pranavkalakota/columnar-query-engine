package columnar.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import columnar.catalog.Catalog;
import columnar.plan.optimizer.Optimizer;
import columnar.sql.Binder;
import columnar.tpch.TpchData;
import columnar.tpch.TpchLoader;
import columnar.tpch.TpchPlans;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** EXPLAIN output against files; -Dexplain.update=true rewrites them. */
class ExplainGoldenTest {

    private static final Path GOLDEN = Path.of("src/test/resources/explain");
    private static final Set<String> ALL = Set.copyOf(Optimizer.names());

    record Case(String name, String sql, Set<String> off) {
        @Override
        public String toString() {
            return name;
        }
    }

    @TempDir
    static Path dir;
    private static final Catalog catalog = new Catalog();

    @BeforeAll
    static void load() throws IOException {
        TpchData.generate(0.01, dir);
        TpchLoader.load(dir, catalog, 1024);
    }

    static Stream<Case> cases() {
        return Stream.of(
                new Case("q1", TpchPlans.Q1_SQL, Set.of()),
                new Case("q3", TpchPlans.Q3_SQL, Set.of()),
                new Case("q3-no-pushdown", TpchPlans.Q3_SQL, Set.of("pushdown")),
                new Case("q3-no-buildside", TpchPlans.Q3_SQL, Set.of("buildside")),
                new Case("q3-unoptimized", TpchPlans.Q3_SQL, ALL),
                new Case("q6", TpchPlans.Q6_SQL, Set.of()),
                new Case("q12", TpchPlans.Q12_SQL, Set.of()),
                new Case("q14", TpchPlans.Q14_SQL, Set.of()),
                new Case("where-false", "SELECT l_orderkey FROM lineitem, orders WHERE l_orderkey = o_orderkey"
                        + " AND 1 = 0 AND l_quantity > 5", Set.of()),
                new Case("having", "SELECT l_returnflag, count(*) AS n FROM lineitem GROUP BY l_returnflag"
                        + " HAVING count(*) > 100 AND l_returnflag <> 'N' ORDER BY n", Set.of()),
                new Case("fold", "SELECT p_name, p_size + (2 * 3) AS s FROM part WHERE p_size > 10 - 5 AND (1 < 2"
                        + " OR p_name LIKE '%x%') AND NULL IS NULL", Set.of()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void matchesGoldenFile(Case c) throws IOException {
        String actual = PlanPrinter.print(Optimizer.optimize(Binder.bind(c.sql(), catalog).plan(), c.off()), catalog);
        Path file = GOLDEN.resolve(c.name() + ".txt");
        if (Boolean.getBoolean("explain.update")) {
            Files.writeString(file, actual, StandardCharsets.UTF_8);
        }
        assertEquals(Files.readString(file, StandardCharsets.UTF_8), actual, c.name() + " with off=" + c.off());
    }
}
