package columnar.plan.optimizer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import columnar.Engine;
import columnar.ExecConfig;
import columnar.catalog.Catalog;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.sql.Binder;
import columnar.storage.InMemoryTable;
import columnar.storage.colfile.ColFileReader;
import columnar.storage.colfile.ColFileWriter;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import columnar.vector.LongVector;
import columnar.vector.VectorBatch;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ColumnPruningTest {

    private static final Catalog CATALOG = new Catalog()
            .register("t", InMemoryTable.of(Schema.of(Field.of("t_id", DataType.INT64), Field.of("t_k", DataType.INT32),
                    Field.of("t_g", DataType.VARCHAR), Field.of("t_v", DataType.DOUBLE)), List.of()))
            .register("u", InMemoryTable.of(Schema.of(Field.of("u_id", DataType.INT64),
                    Field.of("u_s", DataType.VARCHAR), Field.of("u_w", DataType.DOUBLE)), List.of()));

    /** Each scan's columns, probe side first. */
    private static List<List<String>> scans(String sql) {
        List<List<String>> out = new ArrayList<>();
        collect(new ColumnPruning().apply(Binder.bind(sql, CATALOG).plan()), out);
        return out;
    }

    private static void collect(Plan plan, List<List<String>> out) {
        if (plan instanceof Plan.Scan s) {
            out.add(s.columns());
        }
        Plans.inputs(plan).forEach(p -> collect(p, out));
    }

    @Test
    @DisplayName("columns used only by ORDER BY, GROUP BY or WHERE are still read")
    void keepsClauseOnlyColumns() {
        assertEquals(List.of(List.of("t_id", "t_k", "t_g")), scans("SELECT t_id FROM t WHERE t_k > 1 ORDER BY t_g"));
        assertEquals(List.of(List.of("t_g", "t_v")), scans("SELECT sum(t_v) FROM t GROUP BY t_g"));
        assertEquals(List.of(List.of("t_k", "t_v")), scans("SELECT t_v FROM t ORDER BY t_k DESC LIMIT 3"));
    }

    @Test
    @DisplayName("join keys are read on both sides; counting rows needs one column")
    void joinKeysAndCounts() {
        assertEquals(List.of(List.of("t_id"), List.of("u_id", "u_s")),
                scans("SELECT u_s FROM t JOIN u ON t_id = u_id"));
        assertEquals(List.of(List.of("t_id")), scans("SELECT count(*) FROM t"));
        assertEquals(List.of(List.of()), scans("SELECT * FROM t"));
    }

    @Test
    @DisplayName("a file scan reads only the chunks of the columns it keeps")
    void fileBytesDrop(@TempDir Path dir) throws IOException {
        Schema schema = Schema.of(Field.of("a", DataType.INT64), Field.of("b", DataType.INT64),
                Field.of("c", DataType.INT64), Field.of("d", DataType.INT64));
        VectorBatch batch = VectorBatch.allocate(schema, 400);
        for (int r = 0; r < 400; r++) {
            for (int c = 0; c < 4; c++) {
                ((LongVector) batch.column(c)).set(r, r * (c + 1L));
            }
        }
        batch.setRowCount(400);
        Path path = dir.resolve("t.cqf");
        ColFileWriter.write(path, schema, List.of(batch), 100);
        try (ColFileReader file = ColFileReader.open(path)) {
            Plan plan = Plan.scan(file).filter(Expr.col("b").binary(BinaryOp.GREATER, Expr.lit(-1))).select("a");
            long stored = 0;
            long all = 0;
            for (int g = 0; g < file.rowGroupCount(); g++) {
                stored += file.chunk(g, 0).length() + file.chunk(g, 1).length();
                for (int c = 0; c < 4; c++) {
                    all += file.chunk(g, c).length();
                }
            }
            assertEquals(400, new Engine().execute(plan, ExecConfig.vector()).rows().size());
            assertEquals(stored, file.chunkBytesRead());
            new Engine().execute(plan, ExecConfig.vector().rule("prune", false));
            assertEquals(stored + all, file.chunkBytesRead());
        }
    }
}
