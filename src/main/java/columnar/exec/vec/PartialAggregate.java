package columnar.exec.vec;

import java.util.List;
import java.util.function.IntSupplier;

/** An aggregate several workers fold separately, then merge. */
public interface PartialAggregate<T> extends VectorOperator {

    /** Folds all input; morsel names the latest batch's morsel. */
    void accumulate(IntSupplier morsel);

    /** Folds in the others' state; next() then emits the total. */
    void merge(List<T> others);
}
