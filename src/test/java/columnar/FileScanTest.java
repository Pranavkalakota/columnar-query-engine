package columnar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import columnar.exec.agg.Aggregate;
import columnar.exec.row.BatchRow;
import columnar.exec.row.ObjectRow;
import columnar.exec.row.Row;
import columnar.exec.row.RowOperator;
import columnar.exec.vec.VectorOperator;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.IntVector;
import columnar.vector.LongVector;
import columnar.vector.StringVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Ten groups of 100 rows; only id is sorted. */
class FileScanTest {

    private static final Schema SCHEMA = Schema.of(Field.of("id", DataType.INT32), Field.of("v", DataType.INT64),
            Field.of("s", DataType.VARCHAR));
    private static final int ROWS = 1000;

    @TempDir
    Path dir;
    private ColFileReader file;
    private final Engine engine = new Engine();

    @BeforeEach
    void write() throws IOException {
        VectorBatch batch = VectorBatch.allocate(SCHEMA, ROWS);
        for (int r = 0; r < ROWS; r++) {
            ((IntVector) batch.column(0)).set(r, r);
            ((LongVector) batch.column(1)).set(r, r * 7919L % 1000);
            ((StringVector) batch.column(2)).append("row" + r);
        }
        batch.setRowCount(ROWS);
        Path path = dir.resolve("t.cqf");
        ColFileWriter.write(path, SCHEMA, List.of(batch), 100);
        file = ColFileReader.open(path);
    }

    @AfterEach
    void close() throws IOException {
        file.close();
    }

    /** Stored bytes of these columns over groups from..to-1. */
    private long stored(int from, int to, int... columns) {
        long bytes = 0;
        for (int g = from; g < to; g++) {
            for (int c : columns) {
                bytes += file.chunk(g, c).length();
            }
        }
        return bytes;
    }

    private static Expr idAtLeast(long n) {
        return Expr.col("id").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(n));
    }

    private static List<List<Object>> ids(int from, int to) {
        return IntStream.range(from, to).mapToObj(id -> List.<Object>of(id)).toList();
    }

    /** Checks the rows, and exactly how many bytes they cost. */
    private void check(Plan plan, ExecConfig config, List<List<Object>> rows, long bytes) {
        long before = file.chunkBytesRead();
        assertEquals(rows, engine.execute(plan, config).rows(), config.toString());
        assertEquals(bytes, file.chunkBytesRead() - before, config.toString());
    }

    @ParameterizedTest
    @EnumSource
    @DisplayName("a scan reads only the columns it names")
    void readsNamedColumns(EngineKind kind) {
        check(Plan.scan(file, "id"), ExecConfig.of(kind).batchSize(7), ids(0, ROWS), stored(0, 10, 0));
        long before = file.chunkBytesRead();
        assertEquals(List.of("row999", 999), engine.execute(Plan.scan(file, "s", "id"), ExecConfig.of(kind))
                .rows().get(999), "columns come back in the order asked");
        assertEquals(stored(0, 10, 0, 2), file.chunkBytesRead() - before);
    }

    @ParameterizedTest
    @EnumSource
    @DisplayName("a filter on the scan skips groups, unless zone maps are off")
    void filterPrunes(EngineKind kind) {
        Plan plan = Plan.scan(file, "id").filter(idAtLeast(850));
        check(plan, ExecConfig.of(kind), ids(850, ROWS), stored(8, 10, 0));
        check(plan, ExecConfig.of(kind).zoneMaps(false), ids(850, ROWS), stored(0, 10, 0));
    }

    @ParameterizedTest
    @EnumSource
    @DisplayName("a filter above a limit never prunes, since the limit counts rows")
    void limitBlocksPruning(EngineKind kind) {
        check(Plan.scan(file, "id").limit(150).filter(idAtLeast(120)), ExecConfig.of(kind), ids(120, 150),
                stored(0, 2, 0));
    }

    @ParameterizedTest
    @EnumSource
    @DisplayName("with every group skipped, nothing is read and COUNT is still 0")
    void everythingPruned(EngineKind kind) {
        Plan plan = Plan.scan(file).filter(idAtLeast(5000)).aggregate(List.of(), List.of(Aggregate.countStar("n")));
        check(plan, ExecConfig.of(kind), List.of(List.of(0L)), 0);
    }

    @ParameterizedTest
    @EnumSource
    @DisplayName("a scan refuses next() before open() and restarts when reopened")
    void lifecycle(EngineKind kind) {
        ExecConfig config = ExecConfig.of(kind).batchSize(64);
        Plan plan = Plan.scan(file, "id");
        if (kind == EngineKind.VECTOR) {
            VectorOperator scan = engine.vectorPlan(plan, config);
            assertThrows(IllegalStateException.class, scan::next);
            for (int pass = 0; pass < 2; pass++) {
                scan.open();
                for (int[] batch : new int[][] {{0, 64}, {64, 36}, {100, 64}}) {
                    VectorBatch next = scan.next();
                    assertEquals(batch[0], next.column(0).valueAt(0));
                    assertEquals(batch[1], next.rowCount(), "a batch ends where its group does");
                }
            }
            return;
        }
        RowOperator scan = engine.rowPlan(plan, config);
        assertThrows(IllegalStateException.class, scan::next);
        for (int pass = 0; pass < 2; pass++) {
            scan.open();
            for (int id = 0; id < 150; id++) {
                Row row = scan.next();
                assertEquals(kind == EngineKind.ROW_BOXED ? ObjectRow.class : BatchRow.class, row.getClass());
                assertEquals(id, row.getInt(0));
            }
        }
    }
}
