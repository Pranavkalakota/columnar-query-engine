package columnar.exec.parallel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class WorkerPoolTest {

    @Test
    @DisplayName("every morsel runs once, in increasing order per worker")
    void everyMorselOnce() {
        for (int threads : new int[] {1, 2, 3, 8, 32}) {
            for (int count : new int[] {0, 1, 5, 1000}) {
                AtomicIntegerArray runs = new AtomicIntegerArray(count);
                MorselQueue queue = new MorselQueue(count);
                WorkerPool.run(threads, queue, w -> {
                    MorselQueue.Cursor cursor = queue.cursor();
                    int last = -1;
                    for (int m; (m = cursor.advance()) >= 0; last = m) {
                        assertTrue(m > last && m == cursor.current());
                        runs.incrementAndGet(m);
                    }
                });
                for (int m = 0; m < count; m++) {
                    assertEquals(1, runs.get(m), "morsel " + m);
                }
            }
        }
    }

    @Test
    @DisplayName("a failing worker stops the rest, and nothing runs after the throw")
    void failureCancels() {
        for (int threads : new int[] {1, 2, 3, 8, 32}) {
            for (int repeat = 0; repeat < 100; repeat++) {
                MorselQueue queue = new MorselQueue(1_000_000_000);
                AtomicInteger running = new AtomicInteger();
                Error boom = new AssertionError("injected");
                int failing = repeat % threads;
                Error thrown = assertThrows(Error.class, () -> WorkerPool.run(threads, queue, w -> {
                    running.incrementAndGet();
                    try {
                        MorselQueue.Cursor cursor = queue.cursor();
                        while (cursor.advance() >= 0) {
                            if (w == failing) {
                                throw boom;
                            }
                        }
                    } finally {
                        running.decrementAndGet();
                    }
                }));
                assertSame(boom, thrown);
                assertEquals(0, running.get());
            }
        }
    }

    @Test
    @DisplayName("a thread that cannot start fails the query instead of hanging it")
    void rejectedThread() {
        ExecutorService closed = Executors.newSingleThreadExecutor();
        closed.shutdown();
        MorselQueue queue = new MorselQueue(10);
        assertThrows(RuntimeException.class, () -> WorkerPool.run(4, queue, w -> { }, closed));
        assertTrue(queue.cancelled());
    }

    @Test
    @DisplayName("interrupting the caller cancels the workers and waits for them")
    void interruptedCaller() {
        MorselQueue queue = new MorselQueue(Integer.MAX_VALUE);
        Thread caller = Thread.currentThread();
        CountDownLatch done = new CountDownLatch(1);
        assertThrows(CancellationException.class, () -> WorkerPool.run(2, queue, w -> {
            if (w == 1) {
                caller.interrupt();
                while (!queue.cancelled()) {
                    Thread.onSpinWait();
                }
                done.countDown();
            }
        }));
        assertEquals(0, done.getCount());
        assertTrue(Thread.interrupted(), "the interrupt is passed on");
    }
}
