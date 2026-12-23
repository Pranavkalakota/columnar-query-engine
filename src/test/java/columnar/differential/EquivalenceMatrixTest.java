package columnar.differential;

import static columnar.differential.OracleAssertions.assertMatches;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.plan.optimizer.Optimizer;
import columnar.storage.InMemoryTable;
import columnar.storage.RowGroupFile;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.parquet.ParquetReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchData;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/** Every query, source, engine and batch size, against DuckDB. */
class EquivalenceMatrixTest {

    static final int[] BATCH_SIZES = {1, 2, 3, 7, 64, 1000, 1024, 1025, 65536};

    private static final int T_ROWS = 70_000;
    private static final int U_ROWS = 600;
    /** No batch size divides this, so batches straddle its end. */
    private static final int GROUP_ROWS = 3001;
    private static final int[] THREADS = {2, 3, 8, 32};

    private static final Schema T = Schema.of(
            Field.of("t_id", DataType.INT64), Field.of("t_k", DataType.INT32),
            Field.of("t_g", DataType.VARCHAR), Field.of("t_d", DataType.DATE),
            Field.of("t_v", DataType.DOUBLE), Field.of("t_n", DataType.INT64));

    private static final Schema U = Schema.of(
            Field.of("u_id", DataType.INT64), Field.of("u_n", DataType.INT64),
            Field.of("u_s", DataType.VARCHAR), Field.of("u_w", DataType.DOUBLE));

    private static final Schema S = Schema.of(Field.of("s_id", DataType.INT32),
            Field.of("s_g", DataType.VARCHAR), Field.of("s_v", DataType.DOUBLE));

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static InMemoryTable t;
    private static InMemoryTable u;
    private static InMemoryTable s;
    private static final Map<InMemoryTable, RowGroupFile> FILES = new IdentityHashMap<>();
    private static final Map<InMemoryTable, RowGroupFile> PARQUET = new IdentityHashMap<>();

    /** Where rows come from, and whether scans may prune. */
    private enum Source { MEMORY, COLFILE, COLFILE_NO_ZONE_MAPS, PARQUET }

    record Query(String name, String sql, boolean ordered, Supplier<Plan> plan) {
    }

    @BeforeAll
    static void load() {
        oracle = DuckDbOracle.inMemory();
        Random random = new Random(20261204L);
        t = SyntheticTables.create(oracle, "t", T, T_ROWS, random);
        u = SyntheticTables.create(oracle, "u", U, U_ROWS, random);
        s = SyntheticTables.create(oracle, "s", S, 10_000, random);
        parquet(t, "t");
        parquet(u, "u");
        parquet(s, "s");
    }

    /** DuckDB writes the oracle's copy of a table as Parquet. */
    private static void parquet(InMemoryTable table, String name) {
        Path path = dir.resolve(name + ".parquet");
        oracle.execute("COPY " + name + " TO '" + DuckDbOracle.quote(path) + "' (FORMAT PARQUET, ROW_GROUP_SIZE "
                + GROUP_ROWS + ")");
        open(table, path);
    }

    private static void open(InMemoryTable table, Path path) {
        try {
            PARQUET.put(table, ParquetReader.open(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!PARQUET.get(table).schema().toString().equals(table.schema().toString())) {
            throw new IllegalStateException(path + " has schema " + PARQUET.get(table).schema());
        }
    }

    @AfterAll
    static void close() throws IOException {
        for (RowGroupFile file : FILES.values()) {
            file.close();
        }
        for (RowGroupFile file : PARQUET.values()) {
            file.close();
        }
        if (oracle != null) {
            oracle.close();
        }
    }

    @TestFactory
    Stream<DynamicNode> syntheticQueries() {
        return matrix(syntheticSuite());
    }

    @TestFactory
    Stream<DynamicNode> tpchQueries() throws IOException {
        Path sf = dir.resolve("tpch");
        TpchData.generate(0.01, sf);
        for (String table : List.of("customer", "orders", "lineitem", "part")) {
            oracle.registerParquet(table, sf.resolve(table + ".parquet"));
        }
        InMemoryTable customer = tbl(sf, "customer", TpchSchemas.CUSTOMER);
        InMemoryTable orders = tbl(sf, "orders", TpchSchemas.ORDERS);
        InMemoryTable lineitem = tbl(sf, "lineitem", TpchSchemas.LINEITEM);
        InMemoryTable part = tbl(sf, "part", TpchSchemas.PART);
        open(customer, sf.resolve("customer.parquet"));
        open(orders, sf.resolve("orders.parquet"));
        open(lineitem, sf.resolve("lineitem.parquet"));
        open(part, sf.resolve("part.parquet"));
        return matrix(List.of(
                new Query("TPC-H Q1", TpchPlans.Q1_SQL, true, () -> TpchPlans.q1(lineitem)),
                new Query("TPC-H Q3", TpchPlans.Q3_SQL, true,
                        () -> TpchPlans.q3(customer, orders, lineitem)),
                new Query("TPC-H Q3 every group", TpchPlans.Q3_GROUPED_SQL, false,
                        () -> TpchPlans.q3Grouped(customer, orders, lineitem)),
                new Query("TPC-H Q6", TpchPlans.Q6_SQL, true, () -> TpchPlans.q6(lineitem)),
                new Query("TPC-H Q12", TpchPlans.Q12_SQL, true, () -> TpchPlans.q12(orders, lineitem)),
                new Query("TPC-H Q13 counts", TpchPlans.Q13_COUNTS_SQL, false,
                        () -> TpchPlans.q13Counts(customer, orders)),
                new Query("TPC-H Q14", TpchPlans.Q14_SQL, true, () -> TpchPlans.q14(lineitem, part))));
    }

    private static InMemoryTable tbl(Path sf, String table, Schema schema) throws IOException {
        return InMemoryTable.load(sf.resolve(table + ".tbl"), schema, DelimitedOptions.tbl(),
                SyntheticTables.LOAD_BATCH);
    }

    private static Stream<DynamicNode> matrix(List<Query> queries) {
        Engine engine = new Engine();
        return queries.stream().map(query -> {
            ResultTable[] expected = new ResultTable[1];
            List<DynamicNode> sizes = new ArrayList<>();
            for (int batchSize : BATCH_SIZES) {
                sizes.add(DynamicContainer.dynamicContainer("batch " + batchSize,
                        cells(engine, query, expected, kind -> ExecConfig.of(kind).batchSize(batchSize))));
            }
            for (int threads : THREADS) {
                sizes.add(DynamicContainer.dynamicContainer("threads " + threads, parallelCells(engine, query,
                        expected, threads)));
            }
            List<Set<String>> offs = new ArrayList<>(List.of(Set.copyOf(Optimizer.names())));
            Optimizer.names().forEach(rule -> offs.add(Set.of(rule)));
            for (Set<String> off : offs) {
                sizes.add(DynamicContainer.dynamicContainer("rules off " + off, cells(engine, query, expected,
                        kind -> ExecConfig.of(kind).withRulesOff(off))));
            }
            return DynamicContainer.dynamicContainer(query.name(), sizes);
        });
    }

    /** The vector engine on several threads, over every source. */
    private static List<DynamicNode> parallelCells(Engine engine, Query query, ResultTable[] expected, int threads) {
        List<DynamicNode> cells = new ArrayList<>();
        for (Source source : Source.values()) {
            ExecConfig config = ExecConfig.vector().threads(threads).zoneMaps(source != Source.COLFILE_NO_ZONE_MAPS);
            cells.add(cell(engine, query, expected, source, config));
        }
        return cells;
    }

    /** One test per engine and source. */
    private static List<DynamicNode> cells(Engine engine, Query query, ResultTable[] expected,
            Function<EngineKind, ExecConfig> configs) {
        List<DynamicNode> cells = new ArrayList<>();
        for (EngineKind kind : EngineKind.values()) {
            for (Source source : Source.values()) {
                ExecConfig config = configs.apply(kind).zoneMaps(source != Source.COLFILE_NO_ZONE_MAPS);
                cells.add(cell(engine, query, expected, source, config));
            }
        }
        return cells;
    }

    private static DynamicNode cell(Engine engine, Query query, ResultTable[] expected, Source source,
            ExecConfig config) {
        return DynamicTest.dynamicTest(config.engine() + " " + source, () -> {
            if (expected[0] == null) {
                expected[0] = oracle.query(query.sql());
            }
            Plan plan = switch (source) {
                case MEMORY -> query.plan().get();
                case PARQUET -> onFiles(query.plan().get(), PARQUET::get);
                default -> onFiles(query.plan().get(), table -> FILES.computeIfAbsent(table,
                        EquivalenceMatrixTest::file));
            };
            assertMatches(expected[0], engine.execute(plan, config), query.ordered(),
                    query.name() + " on " + source + " " + config);
        });
    }

    /** The same plan, with every table scan reading a file. */
    private static Plan onFiles(Plan plan, Function<InMemoryTable, RowGroupFile> files) {
        return switch (plan) {
            case Plan.Scan s -> new Plan.FileScan(files.apply(s.table()), s.columns());
            case Plan.FileScan s -> s;
            case Plan.Filter f -> new Plan.Filter(onFiles(f.input(), files), f.predicate());
            case Plan.Project p -> new Plan.Project(onFiles(p.input(), files), p.names(), p.expressions());
            case Plan.Aggregation a -> new Plan.Aggregation(onFiles(a.input(), files), a.keys(), a.aggregates());
            case Plan.Sort s -> new Plan.Sort(onFiles(s.input(), files), s.keys());
            case Plan.Limit l -> new Plan.Limit(onFiles(l.input(), files), l.count());
            case Plan.Join j -> j.over(onFiles(j.probe(), files), onFiles(j.build(), files));
        };
    }

    private static ColFileReader file(InMemoryTable table) {
        try {
            Path path = dir.resolve("table" + FILES.size() + ".cqf");
            ColFileWriter.write(path, table.schema(), table.batches(), GROUP_ROWS);
            return ColFileReader.open(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Query> syntheticSuite() {
        Expr kInRange = and(cmp("t_k", BinaryOp.GREATER_OR_EQUAL, Expr.lit(10L)),
                cmp("t_k", BinaryOp.LESS, Expr.lit(30L)));
        Expr scaled = Expr.col("t_v").binary(BinaryOp.MULTIPLY, Expr.lit(2.0))
                .binary(BinaryOp.ADD, Expr.lit(1.0));
        return List.of(
                new Query("every row, every column",
                        "SELECT t_id, t_k, t_g, t_d, t_v, t_n FROM t", false,
                        () -> Plan.scan(t)),
                new Query("filter then computed projection",
                        "SELECT t_id, t_v * 2.0 + 1.0 AS x, t_g FROM t WHERE t_k >= 10 AND t_k < 30", false,
                        () -> Plan.scan(t).filter(kInRange)
                                .project(List.of("t_id", "x", "t_g"),
                                        List.of(Expr.col("t_id"), scaled, Expr.col("t_g")))),
                new Query("narrow range on a sorted column",
                        "SELECT s_v, s_id, s_g FROM s WHERE s_id >= 4000 AND s_id < 4500", false,
                        () -> Plan.scan(s, "s_v", "s_id", "s_g").filter(
                                and(cmp("s_id", BinaryOp.GREATER_OR_EQUAL, Expr.lit(4000L)),
                                        cmp("s_id", BinaryOp.LESS, Expr.lit(4500L))))),
                new Query("string equality filter",
                        "SELECT t_id, t_g FROM t WHERE t_g = 'ab'", false,
                        () -> Plan.scan(t, "t_id", "t_g").filter(cmp("t_g", BinaryOp.EQUAL, Expr.lit("ab")))),
                new Query("group by a string with NULLs, ordered",
                        "SELECT t_g, count(*) AS c, sum(t_v) AS s, avg(t_v) AS a FROM t"
                                + " WHERE t_d < DATE '1995-01-01' GROUP BY t_g ORDER BY t_g", true,
                        () -> Plan.scan(t).filter(cmp("t_d", BinaryOp.LESS, Expr.date("1995-01-01")))
                                .aggregate(List.of("t_g"), List.of(Aggregate.countStar("c"),
                                        Aggregate.sum(Expr.col("t_v"), "s"), Aggregate.avg(Expr.col("t_v"), "a")))
                                .sort(SortKey.asc("t_g"))),
                new Query("group by int and date",
                        "SELECT t_k, t_d, sum(t_v) AS s, count(*) AS c FROM t WHERE t_v >= 50.0 GROUP BY t_k, t_d",
                        false,
                        () -> Plan.scan(t).filter(cmp("t_v", BinaryOp.GREATER_OR_EQUAL, Expr.lit(50.0)))
                                .aggregate(List.of("t_k", "t_d"),
                                        List.of(Aggregate.sum(Expr.col("t_v"), "s"), Aggregate.countStar("c")))),
                new Query("ungrouped over NULLs",
                        "SELECT sum(t_v) AS s, avg(t_v) AS a, count(*) AS c FROM t", true,
                        () -> Plan.scan(t).aggregate(List.of(), List.of(Aggregate.sum(Expr.col("t_v"), "s"),
                                Aggregate.avg(Expr.col("t_v"), "a"), Aggregate.countStar("c")))),
                new Query("ungrouped over an empty input",
                        "SELECT sum(t_v) AS s, count(*) AS c FROM t WHERE t_v < -1.0", true,
                        () -> Plan.scan(t).filter(cmp("t_v", BinaryOp.LESS, Expr.lit(-1.0)))
                                .aggregate(List.of(), List.of(Aggregate.sum(Expr.col("t_v"), "s"),
                                        Aggregate.countStar("c")))),
                new Query("join with fan-out and NULL keys",
                        "SELECT t_id, u_id, u_s FROM t JOIN u ON t_n = u_n WHERE t_k < 25", false,
                        () -> Plan.scan(t).filter(cmp("t_k", BinaryOp.LESS, Expr.lit(25L)))
                                .join(Plan.scan(u), List.of("t_n"), List.of("u_n"))
                                .select("t_id", "u_id", "u_s")),
                new Query("join, group, sort and limit",
                        "SELECT u_s, count(*) AS c, sum(t_v * u_w) AS r FROM t JOIN u ON t_n = u_n"
                                + " GROUP BY u_s ORDER BY c DESC, u_s LIMIT 3", true,
                        () -> Plan.scan(t).join(Plan.scan(u), List.of("t_n"), List.of("u_n"))
                                .aggregate(List.of("u_s"), List.of(Aggregate.countStar("c"), Aggregate.sum(
                                        Expr.col("t_v").binary(BinaryOp.MULTIPLY, Expr.col("u_w")), "r")))
                                .sort(SortKey.desc("c"), SortKey.asc("u_s"))
                                .limit(3)),
                new Query("left join keeps misses and NULL keys",
                        "SELECT t_id, u_id, u_s FROM t LEFT JOIN u ON t_n = u_n WHERE t_k < 25", false,
                        () -> Plan.scan(t).filter(cmp("t_k", BinaryOp.LESS, Expr.lit(25L)))
                                .leftJoin(Plan.scan(u), List.of("t_n"), List.of("u_n"))
                                .select("t_id", "u_id", "u_s")),
                new Query("left join with a filtered build side",
                        "SELECT t_id, u_id, u_w FROM t LEFT JOIN u ON t_n = u_n AND u_w > 0.5", false,
                        () -> Plan.scan(t).leftJoin(Plan.scan(u).filter(cmp("u_w", BinaryOp.GREATER, Expr.lit(0.5))),
                                List.of("t_n"), List.of("u_n")).select("t_id", "u_id", "u_w")),
                new Query("rows with no match, filtered above a left join",
                        "SELECT t_id, t_n FROM t LEFT JOIN u ON t_n = u_n WHERE u_id IS NULL AND t_k < 40", false,
                        () -> Plan.scan(t).leftJoin(Plan.scan(u), List.of("t_n"), List.of("u_n"))
                                .filter(and(Expr.col("u_id").isNull(), cmp("t_k", BinaryOp.LESS, Expr.lit(40L))))
                                .select("t_id", "t_n")),
                new Query("left join keeping the smaller side",
                        "SELECT u_id, count(t_id) AS c FROM u LEFT JOIN t ON u_n = t_n GROUP BY u_id", false,
                        () -> Plan.scan(u).leftJoin(Plan.scan(t), List.of("u_n"), List.of("t_n"))
                                .aggregate(List.of("u_id"), List.of(Aggregate.count(Expr.col("t_id"), "c")))),
                new Query("matches counted per group after a left join",
                        "SELECT t_g, count(u_id) AS m, count(*) AS c, sum(u_w) AS w FROM t LEFT JOIN u ON t_n = u_n"
                                + " GROUP BY t_g ORDER BY t_g", true,
                        () -> Plan.scan(t).leftJoin(Plan.scan(u), List.of("t_n"), List.of("u_n"))
                                .aggregate(List.of("t_g"), List.of(Aggregate.count(Expr.col("u_id"), "m"),
                                        Aggregate.countStar("c"), Aggregate.sum(Expr.col("u_w"), "w")))
                                .sort(SortKey.asc("t_g"))),
                new Query("multi-key sort with a limit across batches",
                        "SELECT t_id, t_d, t_g FROM t ORDER BY t_d DESC, t_g, t_id LIMIT 1500", true,
                        () -> Plan.scan(t, "t_id", "t_d", "t_g")
                                .sort(SortKey.desc("t_d"), SortKey.asc("t_g"), SortKey.asc("t_id"))
                                .limit(1500)),
                new Query("multi-key sort of every row",
                        "SELECT s_id, s_g, s_v FROM s ORDER BY s_g DESC, s_v, s_id", true,
                        () -> Plan.scan(s)
                                .sort(SortKey.desc("s_g"), SortKey.asc("s_v"), SortKey.asc("s_id"))),
                new Query("CASE, IN and LIKE in a grouped aggregate",
                        "SELECT t_g, sum(CASE WHEN t_k IN (1, 2, 3) THEN 1 WHEN t_g LIKE '%b' THEN 2 END) AS c,"
                                + " sum(CASE WHEN t_d < DATE '1995-01-01' THEN t_v WHEN t_g NOT LIKE '_' THEN t_v * 2.0"
                                + " ELSE 0 END) AS s FROM t WHERE t_g NOT IN ('', 'Z') GROUP BY t_g", false,
                        () -> Plan.scan(t).filter(Expr.not(Expr.col("t_g").in(Expr.lit(""), Expr.lit("Z"))))
                                .aggregate(List.of("t_g"), List.of(
                                        Aggregate.sum(Expr.cases(List.of(
                                                Expr.when(Expr.col("t_k").in(Expr.lit(1L), Expr.lit(2L), Expr.lit(3L)),
                                                        Expr.lit(1L)),
                                                Expr.when(Expr.col("t_g").like("%b"), Expr.lit(2L))), null), "c"),
                                        Aggregate.sum(Expr.cases(List.of(
                                                Expr.when(cmp("t_d", BinaryOp.LESS, Expr.date("1995-01-01")),
                                                        Expr.col("t_v")),
                                                Expr.when(Expr.not(Expr.col("t_g").like("_")),
                                                        Expr.col("t_v").binary(BinaryOp.MULTIPLY, Expr.lit(2.0)))),
                                                Expr.lit(0L)), "s")))),
                new Query("CASE projection behind LIKE and a date pair",
                        "SELECT t_id, CASE WHEN t_k < 10 THEN t_v WHEN t_g LIKE 'a%' THEN NULL ELSE t_v + 1.0 END AS x"
                                + " FROM t WHERE t_g LIKE '%' AND t_d <= t_d", false,
                        () -> Plan.scan(t).filter(Expr.col("t_g").like("%")
                                        .binary(BinaryOp.AND, Expr.col("t_d").binary(BinaryOp.LESS_OR_EQUAL, Expr.col("t_d"))))
                                .project(List.of("t_id", "x"), List.of(Expr.col("t_id"), Expr.cases(List.of(
                                        Expr.when(cmp("t_k", BinaryOp.LESS, Expr.lit(10L)), Expr.col("t_v")),
                                        Expr.when(Expr.col("t_g").like("a%"), Expr.nul(DataType.DOUBLE))),
                                        Expr.col("t_v").binary(BinaryOp.ADD, Expr.lit(1.0)))))),
                new Query("limit zero",
                        "SELECT t_id FROM t LIMIT 0", true,
                        () -> Plan.scan(t, "t_id").limit(0)));
    }

    private static Expr cmp(String column, BinaryOp op, Expr literal) {
        return Expr.col(column).binary(op, literal);
    }

    private static Expr and(Expr left, Expr right) {
        return left.binary(BinaryOp.AND, right);
    }
}
