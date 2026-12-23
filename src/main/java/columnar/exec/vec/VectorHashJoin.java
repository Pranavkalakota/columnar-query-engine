package columnar.exec.vec;

import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Equi-join: hash the build side, probe by batch. */
public final class VectorHashJoin implements VectorOperator {

    private final VectorOperator probe;
    /** Null when the table was built elsewhere and is shared. */
    private final VectorOperator build;
    private final JoinTable table;
    private final boolean left;
    private final List<String> probeKeys;
    private final int[] probeKeyColumns;
    private final int probeWidth;
    private final Schema schema;
    private final int batchSize;
    private int[] keep = new int[0];
    private VectorBatch current;
    private int[] matchProbe = new int[0];
    private int[] matchBuild = new int[0];
    private int matches;
    private int emitted;
    private boolean built;

    public VectorHashJoin(VectorOperator probe, VectorOperator build,
            List<String> probeKeys, List<String> buildKeys, int batchSize) {
        this(probe, build, probeKeys, buildKeys, batchSize, false);
    }

    /** Left keeps every probe row, with NULLs where nothing matched. */
    public VectorHashJoin(VectorOperator probe, VectorOperator build,
            List<String> probeKeys, List<String> buildKeys, int batchSize, boolean left) {
        this(probe, build, new JoinTable(build.schema(), buildKeys, left), probeKeys, batchSize);
    }

    /** Probes a built table, which others may share. */
    public VectorHashJoin(VectorOperator probe, JoinTable table, List<String> probeKeys, int batchSize) {
        this(probe, null, table, probeKeys, batchSize);
    }

    private VectorHashJoin(VectorOperator probe, VectorOperator build, JoinTable table,
            List<String> probeKeys, int batchSize) {
        int[] buildKeyColumns = table.keyColumns();
        if (probeKeys.isEmpty() || probeKeys.size() != buildKeyColumns.length) {
            throw new IllegalArgumentException("a join needs matching key lists, got " + probeKeys + " and " + table);
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        }
        this.probe = probe;
        this.build = build;
        this.table = table;
        this.left = table.padded();
        this.probeKeys = List.copyOf(probeKeys);
        this.batchSize = batchSize;
        this.probeKeyColumns = probeKeys.stream().mapToInt(probe.schema()::requireIndexOf).toArray();
        for (int k = 0; k < probeKeyColumns.length; k++) {
            Field left = probe.schema().field(probeKeyColumns[k]);
            Field right = table.schema().field(buildKeyColumns[k]);
            if (left.type() != right.type() || left.scale() != right.scale()) {
                throw new UnsupportedOperationException("cannot join " + left + " with " + right);
            }
        }
        this.probeWidth = probe.schema().size();
        List<Field> fields = new ArrayList<>(probe.schema().fields());
        for (Field f : table.schema().fields()) {
            fields.add(left ? f.asNullable() : f);
        }
        this.schema = Schema.of(fields);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public void open() {
        probe.open();
        if (build != null) {
            build.open();
        }
        built = build == null;
        current = null;
        matches = 0;
        emitted = 0;
    }

    /** Builds first, then emits matches a batch at a time. */
    @Override
    public VectorBatch next() {
        if (!built) {
            table.build(build);
            built = true;
        }
        while (emitted >= matches) {
            current = probe.next();
            if (current == null) {
                return null;
            }
            probeBatch(current);
        }
        int n = Math.min(batchSize, matches - emitted);
        VectorBatch out = VectorBatch.allocate(schema, n);
        out.setRowCount(n);
        for (int c = 0; c < probeWidth; c++) {
            VectorGather.gather(current.column(c), matchProbe, emitted, n, out.column(c));
        }
        table.gather(matchBuild, emitted, n, out, probeWidth);
        emitted += n;
        return out;
    }

    private void probeBatch(VectorBatch batch) {
        matches = 0;
        emitted = 0;
        if (keep.length < batch.selectedCount()) {
            keep = new int[batch.selectedCount()];
        }
        int n = JoinTable.nonNullKeys(batch, probeKeyColumns, keep);
        if (left) {
            padMisses(batch, n);
            return;
        }
        for (int i = 0; i < n; i++) {
            for (int b = table.first(batch, keep[i], probeKeyColumns); b >= 0; b = table.after(b)) {
                addMatch(keep[i], b);
            }
        }
    }

    /** Every row in order; misses get the NULL row. */
    private void padMisses(VectorBatch batch, int n) {
        int[] sel = batch.selection();
        int all = batch.selectedCount();
        int k = 0;
        for (int i = 0; i < all; i++) {
            int row = sel == null ? i : sel[i];
            int before = matches;
            if (k < n && keep[k] == row) {
                k++;
                for (int b = table.first(batch, row, probeKeyColumns); b >= 0; b = table.after(b)) {
                    addMatch(row, b);
                }
            }
            if (matches == before) {
                addMatch(row, table.nullRow());
            }
        }
    }

    private void addMatch(int probeRow, int buildRow) {
        if (matches >= matchProbe.length) {
            int size = Math.max(1024, matchProbe.length * 2);
            matchProbe = Arrays.copyOf(matchProbe, size);
            matchBuild = Arrays.copyOf(matchBuild, size);
        }
        matchProbe[matches] = probeRow;
        matchBuild[matches] = buildRow;
        matches++;
    }

    @Override
    public void close() {
        probe.close();
        if (build != null) {
            build.close();
        }
    }

    @Override
    public String toString() {
        return (left ? "VectorLeftHashJoin" : "VectorHashJoin") + "(on " + probeKeys + ")";
    }
}
