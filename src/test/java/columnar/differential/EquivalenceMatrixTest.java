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
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchData;
import columnar.tpch.TpchQueries;
import columnar.tpch.TpchSchemas;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.DoubleVector;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.StringJoiner;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

class EquivalenceMatrixTest {

    static final int[] BATCH_SIZES = {1, 2, 3, 7, 64, 1000, 1024, 1025, 65536};

    private static final int T_ROWS = 70_000;
    private static final int U_ROWS = 600;
    private static final int LOAD_BATCH = 997;
    private static final String[] STRINGS = {"", "a", "ab", "Z", "é", "😀", "BUILDING", "x y"};

    private static final Schema T = Schema.of(
            Field.of("t_id", DataType.INT64), Field.of("t_k", DataType.INT32),
            Field.of("t_g", DataType.VARCHAR), Field.of("t_d", DataType.DATE),
            Field.of("t_v", DataType.DOUBLE), Field.of("t_n", DataType.INT64));

    private static final Schema U = Schema.of(
            Field.of("u_id", DataType.INT64), Field.of("u_n", DataType.INT64),
            Field.of("u_s", DataType.VARCHAR), Field.of("u_w", DataType.DOUBLE));

    @TempDir
    static Path dir;
    private static DuckDbOracle oracle;
    private static InMemoryTable t;
    private static InMemoryTable u;

    record Query(String name, String sql, boolean ordered, Supplier<Plan> plan) {
    }

    @BeforeAll
    static void load() {
        oracle = DuckDbOracle.inMemory();
        Random random = new Random(20261204L);
        t = synthetic("t", T, T_ROWS, random);
        u = synthetic("u", U, U_ROWS, random);
    }

    @AfterAll
    static void close() {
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
        for (String table : List.of("customer", "orders", "lineitem")) {
            oracle.registerParquet(table, sf.resolve(table + ".parquet"));
        }
        InMemoryTable customer = tbl(sf, "customer", TpchSchemas.CUSTOMER);
        InMemoryTable orders = tbl(sf, "orders", TpchSchemas.ORDERS);
        InMemoryTable lineitem = tbl(sf, "lineitem", TpchSchemas.LINEITEM);
        return matrix(List.of(
                new Query("TPC-H Q1", TpchQueries.Q1_SQL, true, () -> TpchQueries.q1(lineitem)),
                new Query("TPC-H Q3", TpchQueries.Q3_SQL, true,
                        () -> TpchQueries.q3(customer, orders, lineitem)),
                new Query("TPC-H Q3 every group", TpchQueries.Q3_GROUPED_SQL, false,
                        () -> TpchQueries.q3Grouped(customer, orders, lineitem)),
                new Query("TPC-H Q6", TpchQueries.Q6_SQL, true, () -> TpchQueries.q6(lineitem))));
    }

    private static InMemoryTable tbl(Path sf, String table, Schema schema) throws IOException {
        return InMemoryTable.load(sf.resolve(table + ".tbl"), schema, DelimitedOptions.tbl(), LOAD_BATCH);
    }

    private static Stream<DynamicNode> matrix(List<Query> queries) {
        Engine engine = new Engine();
        return queries.stream().map(query -> {
            ResultTable[] expected = new ResultTable[1];
            List<DynamicNode> sizes = new ArrayList<>();
            for (int batchSize : BATCH_SIZES) {
                List<DynamicNode> cells = new ArrayList<>();
                for (EngineKind kind : EngineKind.values()) {
                    ExecConfig config = ExecConfig.of(kind).batchSize(batchSize);
                    cells.add(DynamicTest.dynamicTest(kind.name(), () -> {
                        if (expected[0] == null) {
                            expected[0] = oracle.query(query.sql());
                        }
                        assertMatches(expected[0], engine.execute(query.plan().get(), config),
                                query.ordered(), query.name() + " on " + config);
                    }));
                }
                sizes.add(DynamicContainer.dynamicContainer("batch " + batchSize, cells));
            }
            return DynamicContainer.dynamicContainer(query.name(), sizes);
        });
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
                                .join(Plan.scan(u), "t_n", "u_n")
                                .select("t_id", "u_id", "u_s")),
                new Query("join, group, sort and limit",
                        "SELECT u_s, count(*) AS c, sum(t_v * u_w) AS r FROM t JOIN u ON t_n = u_n"
                                + " GROUP BY u_s ORDER BY c DESC, u_s LIMIT 3", true,
                        () -> Plan.scan(t).join(Plan.scan(u), "t_n", "u_n")
                                .aggregate(List.of("u_s"), List.of(Aggregate.countStar("c"), Aggregate.sum(
                                        Expr.col("t_v").binary(BinaryOp.MULTIPLY, Expr.col("u_w")), "r")))
                                .sort(SortKey.desc("c"), SortKey.asc("u_s"))
                                .limit(3)),
                new Query("multi-key sort with a limit across batches",
                        "SELECT t_id, t_d, t_g FROM t ORDER BY t_d DESC, t_g, t_id LIMIT 1500", true,
                        () -> Plan.scan(t, "t_id", "t_d", "t_g")
                                .sort(SortKey.desc("t_d"), SortKey.asc("t_g"), SortKey.asc("t_id"))
                                .limit(1500)),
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

    private static InMemoryTable synthetic(String name, Schema schema, int rows, Random random) {
        List<VectorBatch> batches = new ArrayList<>();
        List<String> tuples = new ArrayList<>(rows);
        for (int start = 0; start < rows; start += LOAD_BATCH) {
            int size = Math.min(LOAD_BATCH, rows - start);
            VectorBatch batch = VectorBatch.allocate(schema, LOAD_BATCH);
            for (int r = 0; r < size; r++) {
                StringJoiner tuple = new StringJoiner(", ", "(", ")");
                for (int c = 0; c < schema.size(); c++) {
                    tuple.add(fill(batch, c, r, start + r, schema.field(c), random));
                }
                tuples.add(tuple.toString());
            }
            batch.setRowCount(size);
            batches.add(batch);
        }
        StringJoiner columns = new StringJoiner(", ");
        for (Field field : schema.fields()) {
            columns.add(field.name() + " " + SQL_TYPES.get(field.type()));
        }
        oracle.execute("CREATE TABLE " + name + " (" + columns + ")");
        for (int from = 0; from < tuples.size(); from += 5000) {
            oracle.execute("INSERT INTO " + name + " VALUES "
                    + String.join(",\n", tuples.subList(from, Math.min(from + 5000, tuples.size()))));
        }
        return InMemoryTable.of(schema, batches);
    }

    private static final Map<DataType, String> SQL_TYPES = Map.of(
            DataType.INT32, "INTEGER", DataType.INT64, "BIGINT", DataType.DOUBLE, "DOUBLE",
            DataType.DATE, "DATE", DataType.VARCHAR, "VARCHAR");

    private static String fill(VectorBatch batch, int column, int r, long id, Field field, Random random) {
        boolean key = field.name().endsWith("_id");
        boolean isNull = !key && random.nextInt(10) == 0;
        switch (field.type()) {
            case INT64 -> {
                long value = key ? id : random.nextInt(5000);
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((LongVector) batch.column(column)).set(r, value);
                return Long.toString(value);
            }
            case INT32 -> {
                int value = random.nextInt(50);
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((IntVector) batch.column(column)).set(r, value);
                return Integer.toString(value);
            }
            case DATE -> {
                int day = 9000 + random.nextInt(500);
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((IntVector) batch.column(column)).set(r, day);
                return "DATE '" + LocalDate.ofEpochDay(day) + "'";
            }
            case DOUBLE -> {
                double value = random.nextInt(10_000) / 100.0;
                if (isNull) {
                    batch.column(column).setNull(r);
                    return "NULL";
                }
                ((DoubleVector) batch.column(column)).set(r, value);
                return Double.toString(value);
            }
            case VARCHAR -> {
                StringVector strings = (StringVector) batch.column(column);
                if (isNull) {
                    strings.appendNull();
                    return "NULL";
                }
                String value = STRINGS[random.nextInt(STRINGS.length)];
                strings.append(value);
                return "'" + value + "'";
            }
            default -> throw new IllegalArgumentException("no generator for " + field.type());
        }
    }
}
