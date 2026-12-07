package columnar.exec.vec;

import columnar.expr.Expr;
import columnar.storage.Rechunk;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ZoneMaps;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/** Reads a colfile's row groups, skipping any that cannot match. */
public final class VectorFileScan implements VectorOperator {

    private final ColFileReader file;
    private final List<String> columns;
    private final Schema schema;
    private final Expr prune;
    private final int size;
    private VectorBatch out;
    private VectorBatch group;
    private int nextGroup;
    private int rowInGroup;

    /** A null prune reads everything; the file stays open. */
    public VectorFileScan(ColFileReader file, List<String> columns, Expr prune, int size) {
        this.file = file;
        this.columns = List.copyOf(columns);
        this.schema = file.schema().project(columns);
        this.prune = prune;
        this.size = size;
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        out = VectorBatch.allocate(schema, size);
        group = null;
        nextGroup = 0;
        rowInGroup = 0;
    }

    /** Reuses one batch, so callers copy what they keep. */
    @Override
    public VectorBatch next() {
        if (out == null) {
            throw new IllegalStateException("open() before next()");
        }
        while (group == null || rowInGroup == group.rowCount()) {
            if (!advance()) {
                return null;
            }
        }
        int n = Math.min(size, group.rowCount() - rowInGroup);
        out.reset(size);
        for (int c = 0; c < columns.size(); c++) {
            Rechunk.copy(group.column(c), rowInGroup, out.column(c), 0, n);
        }
        out.setRowCount(n);
        rowInGroup += n;
        return out;
    }

    /** Loads the next group that may match, if any. */
    private boolean advance() {
        group = null;
        rowInGroup = 0;
        while (nextGroup < file.rowGroupCount()) {
            int g = nextGroup++;
            if (prune == null || mayMatch(g)) {
                try {
                    group = file.read(g, columns);
                    return true;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        return false;
    }

    private boolean mayMatch(int g) {
        return ZoneMaps.mayMatch(prune, file.schema(), c -> file.chunk(g, c).stats(), file.rowCount(g));
    }

    @Override
    public void close() {
        out = null;
        group = null;
    }
}
