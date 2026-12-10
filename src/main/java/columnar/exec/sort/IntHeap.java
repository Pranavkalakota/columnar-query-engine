package columnar.exec.sort;

import columnar.exec.sort.IntSort.IntComparator;

/** A binary heap over int[], greatest entry at index 0. */
public final class IntHeap {

    private IntHeap() {
    }

    /** Turns the first n entries into a heap. */
    public static void heapify(int[] heap, int n, IntComparator order) {
        for (int i = n / 2 - 1; i >= 0; i--) {
            siftDown(heap, i, n, order);
        }
    }

    /** Swaps the greatest entry for another one. */
    public static void replaceTop(int[] heap, int n, int value, IntComparator order) {
        heap[0] = value;
        siftDown(heap, 0, n, order);
    }

    private static void siftDown(int[] heap, int at, int n, IntComparator order) {
        int value = heap[at];
        int child;
        while ((child = 2 * at + 1) < n) {
            if (child + 1 < n && order.compare(heap[child + 1], heap[child]) > 0) {
                child++;
            }
            if (order.compare(heap[child], value) <= 0) {
                break;
            }
            heap[at] = heap[child];
            at = child;
        }
        heap[at] = value;
    }
}
