package columnar.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.catalog.Catalog;
import columnar.differential.DuckDbOracle;
import columnar.tpch.TpchData;
import columnar.tpch.TpchPlans;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplTest {

    @TempDir
    static Path dir;

    @BeforeAll
    static void generate() throws IOException {
        TpchData.generate(0.01, dir);
    }

    private static String run(String input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        Repl repl = new Repl(new Catalog(), new BufferedReader(new StringReader(".load tpch " + dir + "\n"
                + ".timer off\n" + input)), out, false);
        repl.run();
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("loads TPC-H, lists tables, shows a schema")
    void dotCommands() throws IOException {
        String out = run(".tables\n.schema part\n.schema nope\n.engine fast\n.batch -1\n.bogus\n");
        assertTrue(out.contains("loaded lineitem: 60,175 rows"), out);
        assertTrue(out.contains("part       2,000 rows"), out);
        assertTrue(out.contains("  p_size             INT32"), out);
        assertTrue(out.contains("Error: usage: .schema <table>, one of [customer, orders, lineitem, part]"), out);
        assertTrue(out.contains("Error: usage: .engine row|rowtuned|vector (now vector)"), out);
        assertTrue(out.contains("Error: usage: .batch <rows>, a positive number"), out);
        assertTrue(out.contains("Error: unknown command .bogus; try .help"), out);
    }

    @Test
    @DisplayName("a statement may span lines and ends at its semicolon")
    void multiLineStatement() throws IOException {
        String out = run(TpchPlans.Q1_SQL.strip() + ";\n");
        assertTrue(out.contains("| l_returnflag | l_linestatus | sum_qty  |"), out);
        assertTrue(out.contains("| A            | F            | 380456.0 |"), out);
        assertTrue(out.endsWith("4 rows\n"), out);
    }

    @Test
    @DisplayName("the last statement runs at end of input even without a semicolon")
    void runsAtEndOfInput() throws IOException {
        String out = run("SELECT count(*) AS n FROM part");
        assertTrue(out.contains("|    n |") || out.contains("| n    |"), out);
        assertTrue(out.contains("| 2000 |"), out);
    }

    @Test
    @DisplayName("EXPLAIN prints the plan tree instead of running it")
    void explain() throws IOException {
        String out = run("EXPLAIN " + TpchPlans.Q3_SQL.strip() + ";\n");
        assertTrue(out.contains("TopN 10 [#3 DESC, #1] (~10 rows)"), out);
        assertTrue(out.contains("HashJoin [l_orderkey] = [o_orderkey] (~20,058 rows)"), out);
        assertTrue(out.contains("Scan customer [c_custkey, c_mktsegment] (1,500 rows)"), out);
        assertTrue(!out.contains("rows\n" + "Run time"), out);
    }

    @Test
    @DisplayName(".rule switches optimizer rules for EXPLAIN and for runs")
    void rules() throws IOException {
        String out = run(".rule prune off\n.rule nope off\nEXPLAIN SELECT p_size FROM part;\n.rule prune on\n"
                + "EXPLAIN SELECT p_size FROM part;\nSELECT count(*) FROM part WHERE 1 = 0;\n");
        assertTrue(out.contains("fold on\npushdown on\nbuildside on\nprune off\n"), out);
        assertTrue(out.contains("Error: usage: .rule <name> on|off, a name from [fold, pushdown, buildside, prune, late]"), out);
        assertTrue(out.contains("  Scan part 9 columns (2,000 rows)"), out);
        assertTrue(out.contains("  Scan part [p_size] (2,000 rows)"), out);
        assertTrue(out.contains("|            0 |"), out);
    }

    @Test
    @DisplayName("errors print with their position, and the prompt goes on")
    void errorsKeepGoing() throws IOException {
        String out = run("SELECT nope FROM part;\nSELECT count(*) FROM part;\n");
        assertTrue(out.contains("Error: line 1, column 8: unknown column 'nope'"), out);
        assertTrue(out.contains("|         2000 |\n"), out);
    }

    @Test
    @DisplayName("a query the vector engine refuses runs on rowtuned, and says so")
    void fallsBack() throws IOException {
        String out = run(".timer on\nSELECT p_retailprice, count(*) FROM part GROUP BY 1 ORDER BY 1 LIMIT 3;\n");
        assertTrue(out.contains("(the vector engine has no kernel for this query: "), out);
        assertTrue(out.contains("3 rows\nRun time: "), out);
        assertTrue(out.contains(" ms on rowtuned"), out);
    }

    @Test
    @DisplayName(".quit stops reading; .engine switches engines")
    void quitAndEngine() throws IOException {
        String out = run(".engine row\n.timer on\nSELECT count(*) FROM part;\n.quit\nSELECT 1 FROM part;\n");
        assertTrue(out.contains("engine: row"), out);
        assertTrue(out.contains(" ms on row\n"), out);
        assertEquals(1, out.split("Run time: ", -1).length - 1, out);
    }

    @Test
    @DisplayName(".load parquet scans a file as a table, with zone maps in EXPLAIN")
    void loadParquet() throws IOException {
        Path file = dir.resolve("nums.parquet");
        try (DuckDbOracle duck = DuckDbOracle.inMemory()) {
            duck.execute("COPY (SELECT range AS n, 'x' || range AS s FROM range(10000)) TO '"
                    + DuckDbOracle.quote(file) + "' (FORMAT PARQUET, ROW_GROUP_SIZE 2048)");
        }
        String out = run(".load parquet " + file + " nums\n.tables\n.schema nums\n"
                + "SELECT count(*) AS c, max(s) AS m FROM nums WHERE n >= 9990;\n"
                + "EXPLAIN SELECT s FROM nums WHERE n = 5;\n.load parquet " + dir + "/missing.parquet x\n");
        assertTrue(out.contains("loaded nums: 10,000 rows from " + file), out);
        assertTrue(out.contains("nums       10,000 rows, file-backed"), out);
        assertTrue(out.contains("  s                  VARCHAR"), out);
        assertTrue(out.contains("| 10 | x9999 |"), out);
        assertTrue(out.contains("Filter, zone maps (n = 5)"), out);
        assertTrue(out.contains("FileScan nums 2 columns (10,000 rows)"), out);
        assertTrue(out.contains("Error: could not load " + dir + "/missing.parquet: no such file"), out);
    }

    @Test
    @DisplayName(".threads runs the vector engine on workers; row engines stay on one")
    void threads() throws IOException {
        String sql = "SELECT count(*) AS n FROM lineitem WHERE l_quantity < 10;\n";
        String out = run(".threads 0\n.threads x\n" + sql + ".threads 4\n.timer on\n" + sql + ".engine rowtuned\n" + sql);
        assertEquals(3, out.split("Error: usage: .threads <n>, a positive number", -1).length, out);
        assertTrue(out.contains(" ms on vector, 4 threads\n"), out);
        assertTrue(out.contains(" ms on rowtuned\n"), out);
        String[] counts = out.lines().filter(l -> l.matches("\\| \\d+ \\|")).toArray(String[]::new);
        assertEquals(3, counts.length, out);
        assertEquals(counts[0], counts[1]);
        assertEquals(counts[0], counts[2]);
    }
}
