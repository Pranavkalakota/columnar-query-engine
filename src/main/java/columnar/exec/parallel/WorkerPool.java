package columnar.exec.parallel;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/** Runs one query phase on several threads, the caller included. */
public final class WorkerPool {

    private static final AtomicInteger NAMES = new AtomicInteger();

    /** Daemon threads, reused between queries and dropped when idle. */
    private static final ExecutorService THREADS = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 10,
            TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "columnar-worker-" + NAMES.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            });

    private WorkerPool() {
    }

    /** Returns once every worker stopped; rethrows the first failure. */
    public static void run(int workers, MorselQueue queue, IntConsumer worker) {
        run(workers, queue, worker, THREADS);
    }

    static void run(int workers, MorselQueue queue, IntConsumer worker, ExecutorService threads) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch running = new CountDownLatch(workers - 1);
        for (int w = 1; w < workers; w++) {
            int id = w;
            try {
                threads.execute(() -> {
                    try {
                        guard(worker, id, queue, failure);
                    } finally {
                        running.countDown();
                    }
                });
            } catch (Throwable noThread) {
                fail(noThread, queue, failure);
                running.countDown();
            }
        }
        guard(worker, 0, queue, failure);
        boolean interrupted = await(running, queue);
        Throwable first = failure.get();
        if (interrupted) {
            Thread.currentThread().interrupt();
            first = first == null ? new CancellationException("interrupted while waiting for workers") : first;
        }
        if (first instanceof RuntimeException e) {
            throw e;
        }
        if (first instanceof Error e) {
            throw e;
        }
    }

    private static void guard(IntConsumer worker, int id, MorselQueue queue, AtomicReference<Throwable> failure) {
        try {
            worker.accept(id);
        } catch (Throwable e) {
            fail(e, queue, failure);
        }
    }

    /** Keeps the first failure and stops the other workers. */
    private static void fail(Throwable e, MorselQueue queue, AtomicReference<Throwable> failure) {
        failure.compareAndSet(null, e);
        queue.cancel();
    }

    /** Waits for every worker, even when interrupted; says whether it was. */
    private static boolean await(CountDownLatch running, MorselQueue queue) {
        boolean interrupted = false;
        while (true) {
            try {
                running.await();
                return interrupted;
            } catch (InterruptedException e) {
                interrupted = true;
                queue.cancel();
            }
        }
    }
}
