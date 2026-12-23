package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.differential.DuckDbOracle;
import columnar.differential.ResultTable;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Q1 and Q6 on one lineitem, as DOUBLE and DECIMAL. */
public final class DecimalBenchmark {

    private static final Map<String, String> QUERIES = Map.of("Q1", TpchPlans.Q1_SQL, "Q6", TpchPlans.Q6_SQL);
    private static final List<ExecConfig> CONFIGS = List.of(ExecConfig.vector(), ExecConfig.vector().threads(8),
            ExecConfig.rowTuned());

    private DecimalBenchmark() {
    }

    /** Arguments: directory, warmups, runs. */
    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 9;
        System.out.println(Benchmark.environment() + ", " + data + ", in memory");
        Map<String, Object> answers = new LinkedHashMap<>();
        for (boolean decimal : new boolean[] {false, true}) {
            Schema schema = decimal ? decimals(TpchSchemas.LINEITEM) : TpchSchemas.LINEITEM;
            Catalog catalog = new Catalog().register("lineitem", InMemoryTable.load(data.resolve("lineitem.tbl"),
                    schema, DelimitedOptions.tbl(), ExecConfig.DEFAULT_BATCH_SIZE));
            for (String query : List.of("Q1", "Q6")) {
                Plan plan = Binder.bind(QUERIES.get(query), catalog).plan();
                for (ExecConfig config : CONFIGS) {
                    String name = query + " " + (decimal ? "DECIMAL " : "DOUBLE ") + label(config);
                    Benchmark.Result r = Benchmark.measure(name, warmups, runs,
                            () -> new Engine().execute(plan, config).rows());
                    answers.put(name, r.last());
                    System.out.println(r);
                }
            }
        }
        exactness(answers);
        duckdb(data, warmups, runs, answers);
    }

    /** TPC-H's money columns are DECIMAL(15,2) in the spec. */
    static Schema decimals(Schema schema) {
        List<Field> fields = new ArrayList<>();
        for (Field f : schema.fields()) {
            fields.add(f.type() == DataType.DOUBLE ? new Field(f.name(), DataType.DECIMAL, f.nullable(), 2) : f);
        }
        return Schema.of(fields);
    }

    private static String label(ExecConfig config) {
        return config.engine() + " " + config.threads() + "t";
    }

    /** DOUBLE sums move with thread count; DECIMAL sums do not. */
    private static void exactness(Map<String, Object> answers) {
        for (String type : List.of("DOUBLE", "DECIMAL")) {
            Object one = cell(answers.get("Q1 " + type + " VECTOR 1t"), 0, 5);
            Object eight = cell(answers.get("Q1 " + type + " VECTOR 8t"), 0, 5);
            Object row = cell(answers.get("Q1 " + type + " ROW_TUNED 1t"), 0, 5);
            System.out.printf("Q1 sum_charge %-7s 1t %s, 8t %s, row %s, all equal: %b%n", type, one, eight, row,
                    one.equals(eight) && one.equals(row));
        }
    }

    private static Object cell(Object rows, int row, int column) {
        return ((List<?>) ((List<?>) rows).get(row)).get(column);
    }

    /** DuckDB on the same rows; DECIMAL answers must match. */
    private static void duckdb(Path data, int warmups, int runs, Map<String, Object> answers) {
        try (DuckDbOracle duck = DuckDbOracle.inMemory()) {
            duck.execute("CREATE TABLE lineitem_double AS SELECT * FROM read_parquet('"
                    + DuckDbOracle.quote(data.resolve("lineitem.parquet")) + "')");
            duck.execute("CREATE TABLE lineitem_decimal AS SELECT * REPLACE (CAST(l_quantity AS DECIMAL(15,2))"
                    + " AS l_quantity, CAST(l_extendedprice AS DECIMAL(15,2)) AS l_extendedprice,"
                    + " CAST(l_discount AS DECIMAL(15,2)) AS l_discount, CAST(l_tax AS DECIMAL(15,2)) AS l_tax)"
                    + " FROM lineitem_double");
            for (String table : List.of("lineitem_double", "lineitem_decimal")) {
                for (String query : List.of("Q1", "Q6")) {
                    String sql = QUERIES.get(query).replace("FROM lineitem", "FROM " + table);
                    for (int threads : new int[] {1, Runtime.getRuntime().availableProcessors()}) {
                        duck.execute("SET threads = " + threads);
                        Benchmark.Result r = Benchmark.measure(query + " duckdb " + table.substring(9) + " "
                                + threads + "t", warmups, runs, () -> duck.query(sql));
                        System.out.println(r);
                        if (table.endsWith("decimal")) {
                            check(query, ((ResultTable) r.last()).rows(), answers.get(query + " DECIMAL VECTOR 1t"));
                        }
                    }
                }
            }
        }
    }

    private static void check(String query, List<List<Object>> duck, Object mine) {
        int column = query.equals("Q1") ? 5 : 0;
        BigDecimal theirs = (BigDecimal) duck.get(0).get(column);
        BigDecimal ours = (BigDecimal) cell(mine, 0, column);
        if (theirs.compareTo(ours) != 0) {
            throw new IllegalStateException(query + ": DuckDB " + theirs + ", this engine " + ours);
        }
    }
}
