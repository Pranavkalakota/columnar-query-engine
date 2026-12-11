package columnar.expr.vec;

import columnar.vector.VectorBatch;

/** An integer expression evaluated over a batch. */
public interface LongKernel {

    /** Writes n values; true when all are valid. */
    boolean evaluate(VectorBatch batch, int[] sel, int n, long[] out, boolean[] valid);
}
