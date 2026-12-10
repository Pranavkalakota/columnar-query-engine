package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.exec.row.Row;
import columnar.exec.row.RowOperator;
import columnar.exec.sort.SortKey;
import columnar.exec.vec.VectorOperator;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchSchemas;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

/** Times an ORDER BY of lineitem, with an optional LIMIT. */
public final class SortBenchmark {

    private SortBenchmark() {
    }

    /** Ends on the primary key, so the order is total. */
    public static final List<SortKey> ORDER = List.of(SortKey.asc("l_shipdate"),
            SortKey.desc("l_extendedprice"), SortKey.asc("l_orderkey"), SortKey.asc("l_linenumber"));

    /** Order-sensitive, so equal checksums mean equal order. */
    private static long mix(long hash, long orderKey, long lineNumber) {
        return hash * 1_000_003L + orderKey * 8 + lineNumber;
    }

    /** Streams the output; boxing 600K rows would swamp the sort. */
    public static Object runRow(RowOperator sort) {
        long hash = 17;
        try (sort) {
            sort.open();
            Row row;
            while ((row = sort.next()) != null) {
                hash = mix(hash, row.getLong(0), row.getLong(3));
            }
        }
        return hash;
    }

    public static Object runVector(VectorOperator sort) {
        long hash = 17;
        try (sort) {
            sort.open();
            VectorBatch batch;
            while ((batch = sort.next()) != null) {
                LongVector orderKey = (LongVector) batch.column(0);
                LongVector lineNumber = (LongVector) batch.column(3);
                for (int r = 0; r < batch.rowCount(); r++) {
                    hash = mix(hash, orderKey.get(r), lineNumber.get(r));
                }
            }
        }
        return hash;
    }

    public static void main(String[] args) throws IOException {
        Path tbl = Path.of(args.length > 0 ? args[0] : "data/sf0.1").resolve("lineitem.tbl");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 11;
        long limit = args.length > 3 ? Long.parseLong(args[3]) : Long.MAX_VALUE;

        InMemoryTable table = InMemoryTable.load(tbl, TpchSchemas.LINEITEM, DelimitedOptions.tbl(), 1024);
        System.out.println(Benchmark.environment());
        System.out.printf("%s: %,d rows, ORDER BY %s%n", tbl, table.rowCount(), ORDER);

        Engine engine = new Engine();
        Plan sort = Plan.scan(table).sort(ORDER);
        Plan plan = limit == Long.MAX_VALUE ? sort : sort.limit(limit);
        Function<EngineKind, Benchmark.Result> measure = kind -> Benchmark.measure(kind.name(), warmups, runs,
                () -> kind == EngineKind.VECTOR
                        ? runVector(engine.vectorPlan(plan, ExecConfig.of(kind)))
                        : runRow(engine.rowPlan(plan, ExecConfig.of(kind))));
        Benchmark.Result boxed = measure.apply(EngineKind.ROW_BOXED);
        Benchmark.Result tuned = measure.apply(EngineKind.ROW_TUNED);
        Benchmark.Result vector = measure.apply(EngineKind.VECTOR);

        System.out.println(boxed);
        System.out.println(tuned);
        System.out.println(vector);
        Benchmark.agree(boxed, tuned, vector);
        System.out.printf("order checksum %s (all three engines agree)%n", vector.last());
        System.out.printf("VECTOR is %.2fx faster than ROW_TUNED%n", tuned.relativeTo(vector));
        System.out.printf("VECTOR is %.2fx faster than ROW_BOXED%n", boxed.relativeTo(vector));
    }
}
