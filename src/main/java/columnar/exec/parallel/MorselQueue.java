package columnar.exec.parallel;

import java.util.concurrent.atomic.AtomicInteger;

/** Hands each morsel to exactly one worker, in increasing order. */
public final class MorselQueue {

    private final int count;
    private final AtomicInteger next = new AtomicInteger();
    private volatile boolean cancelled;

    public MorselQueue(int count) {
        this.count = count;
    }

    /** Makes every later claim come back empty. */
    public void cancel() {
        cancelled = true;
    }

    public boolean cancelled() {
        return cancelled;
    }

    /** One worker's view of the queue. */
    public Cursor cursor() {
        return new Cursor();
    }

    /** Claims morsels for one worker and remembers the latest. */
    public final class Cursor {

        private int current = -1;

        /** The next morsel, or -1 when none are left. */
        public int advance() {
            int claimed = cancelled ? count : next.getAndIncrement();
            if (claimed >= count) {
                return -1;
            }
            current = claimed;
            return claimed;
        }

        /** The morsel claimed last; its rows are in flight. */
        public int current() {
            return current;
        }

        boolean cancelled() {
            return cancelled;
        }
    }
}
