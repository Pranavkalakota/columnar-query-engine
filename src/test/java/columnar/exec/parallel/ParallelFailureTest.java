package columnar.exec.parallel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.RowGroupFile;
import columnar.storage.colfile.ChunkStats;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(120)
class ParallelFailureTest {

    private static final int GROUPS = 4_000;

    /** Made-up rows, with one group that can be told to fail. */
    private static final class FaultyFile implements RowGroupFile {
        private final Schema schema;
        private final AtomicInteger reads = new AtomicInteger();
        private final AtomicInteger inFlight = new AtomicInteger();
        private volatile int failing = -1;
        private volatile Throwable fault;

        FaultyFile(String key) {
            schema = Schema.of(Field.of(key, DataType.INT64));
        }

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public int rowGroupCount() {
            return GROUPS;
        }

        @Override
        public int rowCount(int group) {
            return 3;
        }

        @Override
        public ChunkStats stats(int group, int column) {
            return null;
        }

        @Override
        public VectorBatch read(int group, List<String> columns) throws IOException {
            reads.incrementAndGet();
            inFlight.incrementAndGet();
            try {
                if (group == failing) {
                    if (fault instanceof IOException e) {
                        throw e;
                    }
                    throw (Error) fault;
                }
                VectorBatch batch = VectorBatch.allocate(schema, 3);
                for (int r = 0; r < 3; r++) {
                    ((LongVector) batch.column(0)).set(r, group * 3L + r);
                }
                batch.setRowCount(3);
                return batch;
            } finally {
                inFlight.decrementAndGet();
            }
        }

        @Override
        public long chunkBytesRead() {
            return 0;
        }

        @Override
        public void close() {
        }
    }

    /** Every parallel operator, reading a and for joins also b. */
    private static Map<String, Plan> plans(RowGroupFile a, RowGroupFile b) {
        Aggregate count = Aggregate.countStar("n");
        Plan join = Plan.scan(a).join(Plan.scan(b), List.of("a"), List.of("b"));
        Map<String, Plan> plans = new LinkedHashMap<>();
        plans.put("gather", Plan.scan(a).filter(Expr.col("a").isNotNull()));
        plans.put("aggregate", Plan.scan(a).aggregate(List.of(), List.of(count)));
        plans.put("grouped", Plan.scan(a).aggregate(List.of("a"), List.of(count)));
        plans.put("sort", Plan.scan(a).sort(SortKey.desc("a")));
        plans.put("top n", Plan.scan(a).sort(SortKey.desc("a")).limit(5));
        plans.put("join", join);
        plans.put("join and group", join.aggregate(List.of("b"), List.of(count)));
        return plans;
    }

    @Test
    @DisplayName("a failed read fails the query with that error, leaves nothing running, and the engine recovers")
    void failedReads() {
        Engine engine = new Engine();
        FaultyFile a = new FaultyFile("a");
        FaultyFile b = new FaultyFile("b");
        for (Map.Entry<String, Plan> e : plans(a, b).entrySet()) {
            for (int threads : new int[] {2, 3, 8, 32}) {
                ExecConfig config = ExecConfig.vector().threads(threads);
                int rows = engine.execute(e.getValue(), config).rowCount();
                assertEquals(e.getKey().equals("aggregate") ? 1 : e.getKey().equals("top n") ? 5 : 3 * GROUPS, rows);
                for (int repeat = 0; repeat < 20; repeat++) {
                    boolean buildSide = e.getKey().startsWith("join") && repeat % 2 == 1;
                    FaultyFile faulty = buildSide ? b : a;
                    faulty.fault = repeat % 4 < 2 ? new IOException("injected") : new AssertionError("injected");
                    faulty.failing = new int[] {0, GROUPS / 2, GROUPS - 1}[repeat % 3];
                    Throwable thrown = assertThrows(Throwable.class, () -> engine.execute(e.getValue(), config));
                    assertSame(faulty.fault, thrown instanceof UncheckedIOException u ? u.getCause() : thrown, e.getKey());
                    assertEquals(0, a.inFlight.get() + b.inFlight.get(), "a worker outlived its query");
                    faulty.failing = -1;
                }
                assertEquals(rows, engine.execute(e.getValue(), config).rowCount(), e.getKey() + " after failures");
            }
        }
    }

    @Test
    @DisplayName("one failure stops the other workers long before the file ends")
    void cancelsTheRest() {
        FaultyFile a = new FaultyFile("a");
        a.fault = new AssertionError("injected");
        a.failing = 0;
        Plan plan = Plan.scan(a).aggregate(List.of("a"), List.of(Aggregate.countStar("n")));
        long total = 0;
        for (int repeat = 0; repeat < 100; repeat++) {
            a.reads.set(0);
            assertThrows(AssertionError.class, () -> new Engine().execute(plan, ExecConfig.vector().threads(8)));
            total += a.reads.get();
        }
        assertTrue(total < 100L * GROUPS / 2, total + " groups read across 100 failing queries");
    }

    @Test
    @DisplayName("an overflow inside a worker surfaces as the same error one thread gives")
    void overflowInWorker() {
        Plan plan = Plan.scan(new FaultyFile("a")).aggregate(List.of(), List.of(Aggregate.sum(
                Expr.col("a").binary(columnar.expr.BinaryOp.ADD, Expr.lit(Long.MAX_VALUE - 5_000)), "s")));
        for (int threads : new int[] {1, 2, 8, 32}) {
            assertThrows(ArithmeticException.class,
                    () -> new Engine().execute(plan, ExecConfig.vector().threads(threads)));
        }
    }
}
