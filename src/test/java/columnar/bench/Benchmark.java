package columnar.bench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/** Times a task after warmup, reporting median, min and max. */
public final class Benchmark {

    private Benchmark() {
    }

    /** One measured task. Times are nanoseconds. */
    public record Result(String name, int runs, long median, long min, long max, Object last) {

        public double medianMillis() {
            return median / 1_000_000.0;
        }

        /** How many times slower this is than another result. */
        public double relativeTo(Result faster) {
            return (double) median / faster.median();
        }

        @Override
        public String toString() {
            return "%-22s median %8.2f ms   min %8.2f   max %8.2f   (%d runs)"
                    .formatted(name, medianMillis(), min / 1_000_000.0, max / 1_000_000.0, runs);
        }
    }

    /** Runs warmups, discards them, then times each run. */
    public static Result measure(String name, int warmups, int runs, Supplier<?> task) {
        if (runs < 1) {
            throw new IllegalArgumentException("need at least one measured run");
        }
        settle();
        Object sink = null;
        for (int i = 0; i < warmups; i++) {
            sink = task.get();
        }
        List<Long> times = new ArrayList<>(runs);
        for (int i = 0; i < runs; i++) {
            long start = System.nanoTime();
            sink = task.get();
            times.add(System.nanoTime() - start);
        }
        Collections.sort(times);
        return new Result(name, runs, times.get(times.size() / 2), times.get(0),
                times.get(times.size() - 1), sink);
    }

    /** A benchmark that measures a wrong answer measures nothing. */
    public static void agree(Result... results) {
        for (int i = 1; i < results.length; i++) {
            if (!results[0].last().equals(results[i].last())) {
                throw new IllegalStateException("engines disagree:\n" + results[0].name() + " "
                        + results[0].last() + "\n" + results[i].name() + " " + results[i].last());
            }
        }
    }

    /** Clears the previous engine's garbage before timing this one. */
    private static void settle() {
        System.gc();
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Hardware and JVM, recorded beside every number. */
    public static String environment() {
        Runtime r = Runtime.getRuntime();
        return "%s %s, %d cores, max heap %d MB".formatted(
                System.getProperty("java.vm.name"), System.getProperty("java.version"),
                r.availableProcessors(), r.maxMemory() / (1024 * 1024));
    }
}
