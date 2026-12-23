package columnar.expr.vec;

/** SIMD kernels run only if the Vector API is loaded. */
public final class Simd {

    /** -Dcolumnar.scalar=true turns them off under the same flags. */
    public static final boolean ON = ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent()
            && !Boolean.getBoolean("columnar.scalar");

    private Simd() {
    }
}
