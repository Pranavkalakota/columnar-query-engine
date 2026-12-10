package columnar.exec.sort;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class IntHeapTest {

    @Test
    @DisplayName("keeping n through the heap leaves the n smallest")
    void keepsTheSmallest() {
        Random random = new Random(20261208L);
        for (int trial = 0; trial < 2_000; trial++) {
            int[] values = random.ints(1 + random.nextInt(60), 0, 40).toArray();
            int n = 1 + random.nextInt(values.length);
            int[] heap = Arrays.copyOf(values, n);
            IntHeap.heapify(heap, n, Integer::compare);
            for (int i = n; i < values.length; i++) {
                assertEquals(Arrays.stream(heap).max().getAsInt(), heap[0], "greatest on top");
                if (values[i] < heap[0]) {
                    IntHeap.replaceTop(heap, n, values[i], Integer::compare);
                }
            }
            Arrays.sort(heap);
            Arrays.sort(values);
            assertEquals(Arrays.toString(Arrays.copyOf(values, n)), Arrays.toString(heap));
        }
    }
}
