package columnar.bench;

import columnar.Engine;
import columnar.EngineKind;
import columnar.ExecConfig;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.storage.csv.DelimitedOptions;
import columnar.tpch.TpchQueries;
import columnar.tpch.TpchSchemas;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

public final class Q3Benchmark {

    private Q3Benchmark() {
    }

    public static void main(String[] args) throws IOException {
        Path data = Path.of(args.length > 0 ? args[0] : "data/sf0.1");
        int warmups = args.length > 1 ? Integer.parseInt(args[1]) : 8;
        int runs = args.length > 2 ? Integer.parseInt(args[2]) : 15;

        InMemoryTable customer = InMemoryTable.load(data.resolve("customer.tbl"), TpchSchemas.CUSTOMER,
                DelimitedOptions.tbl(), 1024);
        InMemoryTable orders = InMemoryTable.load(data.resolve("orders.tbl"), TpchSchemas.ORDERS,
                DelimitedOptions.tbl(), 1024);
        InMemoryTable lineitem = InMemoryTable.load(data.resolve("lineitem.tbl"), TpchSchemas.LINEITEM,
                DelimitedOptions.tbl(), 1024);
        System.out.println(Benchmark.environment());
        System.out.printf("%s: customer %,d, orders %,d, lineitem %,d rows%n",
                data, customer.rowCount(), orders.rowCount(), lineitem.rowCount());

        Engine engine = new Engine();
        Plan plan = TpchQueries.q3(customer, orders, lineitem);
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
