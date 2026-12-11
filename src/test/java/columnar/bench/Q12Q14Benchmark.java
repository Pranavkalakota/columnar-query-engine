package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchPlans;
import columnar.tpch.TpchSchemas;
import columnar.types.Schema;
import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Function;

/** Times TPC-H Q12 or Q14 on each engine, from one plan. */
public final class Q12Q14Benchmark {

    private Q12Q14Benchmark() {
    }

    private static InMemoryTable load(Path data, String table, Schema schema) throws IOException {
        return InMemoryTable.load(data.resolve(table + ".tbl"), schema, DelimitedOptions.tbl(), 1024);
    }

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        String query = args.length > 1 ? args[1].toUpperCase() : "Q12";
        int warmups = args.length > 2 ? Integer.parseInt(args[2]) : 8;
        int runs = args.length > 3 ? Integer.parseInt(args[3]) : 15;

        InMemoryTable lineitem = load(data, "lineitem", TpchSchemas.LINEITEM);
        Plan plan = switch (query) {
            case "Q12" -> TpchPlans.q12(load(data, "orders", TpchSchemas.ORDERS), lineitem);
            case "Q14" -> TpchPlans.q14(lineitem, load(data, "part", TpchSchemas.PART));
            default -> throw new IllegalArgumentException("expected Q12 or Q14, got " + query);
        };
        System.out.println(Benchmark.environment());
        System.out.printf("%s %s: lineitem %,d rows%n", data, query, lineitem.rowCount());

        Engine engine = new Engine();
        Function<EngineKind, Benchmark.Result> measure = kind -> Benchmark.measure(kind.name(), warmups, runs,
                () -> engine.execute(plan, ExecConfig.of(kind)).rows());
        Benchmark.Result boxed = measure.apply(EngineKind.ROW_BOXED);
        Benchmark.Result tuned = measure.apply(EngineKind.ROW_TUNED);
        Benchmark.Result vector = measure.apply(EngineKind.VECTOR);

        System.out.println(boxed);
        System.out.println(tuned);
        System.out.println(vector);
        Benchmark.agree(boxed, tuned, vector);
        System.out.printf("result %s (all three engines agree)%n", vector.last());
        System.out.printf("VECTOR is %.2fx faster than ROW_TUNED%n", tuned.relativeTo(vector));
        System.out.printf("VECTOR is %.2fx faster than ROW_BOXED%n", boxed.relativeTo(vector));
    }
}
