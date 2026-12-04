package columnar;

public enum EngineKind {
    ROW_BOXED,
    ROW_TUNED,
    VECTOR;

    public boolean isRow() {
        return this != VECTOR;
    }
}
