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
import java.util.List;
import java.util.function.Function;

/** Times TPC-H Q3 on each engine, from one plan. */
public final class Q3Benchmark {

    private Q3Benchmark() {
    }

    private static InMemoryTable load(Path data, String table, Schema schema) throws IOException {
        return InMemoryTable.load(data.resolve(table + ".tbl"), schema, DelimitedOptions.tbl(), 1024);
    }

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 15;

        InMemoryTable customer = load(data, "customer", TpchSchemas.CUSTOMER);
        InMemoryTable orders = load(data, "orders", TpchSchemas.ORDERS);
        InMemoryTable lineitem = load(data, "lineitem", TpchSchemas.LINEITEM);
        System.out.println(Benchmark.environment());
        System.out.printf("%s: customer %,d, orders %,d, lineitem %,d rows%n",
                data, customer.rowCount(), orders.rowCount(), lineitem.rowCount());

        Engine engine = new Engine();
        Plan plan = TpchPlans.q3(customer, orders, lineitem);
        Function<EngineKind, Benchmark.Result> measure = kind -> Benchmark.measure(kind.name(), warmups, runs,
                () -> engine.execute(plan, ExecConfig.of(kind)).rows());
        Benchmark.Result boxed = measure.apply(EngineKind.ROW_BOXED);
        Benchmark.Result tuned = measure.apply(EngineKind.ROW_TUNED);
        Benchmark.Result vector = measure.apply(EngineKind.VECTOR);

        System.out.println(boxed);
        System.out.println(tuned);
        System.out.println(vector);
        Benchmark.agree(boxed, tuned, vector);
        System.out.printf("%d rows, all three engines agree%n", ((List<?>) vector.last()).size());
        System.out.printf("ROW_TUNED is %.2fx faster than ROW_BOXED%n", boxed.relativeTo(tuned));
        System.out.printf("VECTOR is %.2fx faster than ROW_TUNED%n", tuned.relativeTo(vector));
        System.out.printf("VECTOR is %.2fx faster than ROW_BOXED%n", boxed.relativeTo(vector));
    }
}
