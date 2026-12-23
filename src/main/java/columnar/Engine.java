package columnar;

import columnar.catalog.Catalog;
import columnar.exec.parallel.ParallelAggregate;
import columnar.exec.parallel.ParallelGather;
import columnar.exec.parallel.ParallelSort;
import columnar.exec.parallel.Pipeline;
import columnar.exec.row.BoxedRowScan;
import columnar.exec.row.Row;
import columnar.exec.row.RowAggregate;
import columnar.exec.row.RowFileScan;
import columnar.exec.row.RowFilter;
import columnar.exec.row.RowGroupedAggregate;
import columnar.exec.row.RowHashJoin;
import columnar.exec.row.RowLimit;
import columnar.exec.row.RowOperator;
import columnar.exec.row.RowProject;
import columnar.exec.row.RowScan;
import columnar.exec.row.RowSelect;
import columnar.exec.row.RowSort;
import columnar.exec.row.RowTopN;
import columnar.exec.vec.VectorAggregate;
import columnar.exec.vec.VectorFileScan;
import columnar.exec.vec.VectorFilter;
import columnar.exec.vec.VectorGroupedAggregate;
import columnar.exec.vec.VectorHashJoin;
import columnar.exec.vec.VectorLimit;
import columnar.exec.vec.VectorOperator;
import columnar.exec.vec.VectorProject;
import columnar.exec.vec.VectorScan;
import columnar.exec.vec.VectorSort;
import columnar.exec.vec.VectorTopN;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.plan.optimizer.Optimizer;
import columnar.sql.Binder;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Field;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Runs a logical plan on whichever engine a config names. */
public final class Engine {

    private final Map<InMemoryTable, Map<Integer, InMemoryTable>> cuts = new IdentityHashMap<>();

    /** Binds SQL against the catalog, then runs it. */
    public QueryResult execute(String sql, Catalog catalog, ExecConfig config) {
        return execute(Binder.bind(sql, catalog).plan(), config);
    }

    public QueryResult execute(Plan plan, ExecConfig config) {
        return config.engine() == EngineKind.VECTOR
                ? drain(vectorPlan(plan, config))
                : drain(rowPlan(plan, config));
    }

    /** The physical operator tree, for callers that stream results. */
    public VectorOperator vectorPlan(Plan plan, ExecConfig config) {
        requireSupported(config, EngineKind.VECTOR);
        return vector(Optimizer.optimize(plan, config.rulesOff()), config);
    }

    public RowOperator rowPlan(Plan plan, ExecConfig config) {
        requireSupported(config, config.engine());
        if (config.engine() == EngineKind.VECTOR) {
            throw new IllegalArgumentException("a vector config cannot build a row plan");
        }
        return row(Optimizer.optimize(plan, config.rulesOff()), config);
    }

    private static void requireSupported(ExecConfig config, EngineKind expected) {
        if (config.engine() != expected) {
            throw new IllegalArgumentException("expected a " + expected + " config, got " + config);
        }
        if (config.threads() != 1 && expected != EngineKind.VECTOR) {
            throw new UnsupportedOperationException(expected + " runs on one thread, got " + config.threads());
        }
    }

    private VectorOperator vector(Plan plan, ExecConfig config) {
        int size = config.batchSize();
        if (config.threads() > 1 && streams(plan) && !(plan instanceof Plan.Scan)) {
            return new ParallelGather(pipeline(plan, config), config.threads());
        }
        if (config.threads() > 1 && plan instanceof Plan.Aggregation a && streams(a.input())) {
            Pipeline input = pipeline(a.input(), config);
            return a.keys().isEmpty()
                    ? new ParallelAggregate<>(input, in -> new VectorAggregate(in, a.aggregates()), config.threads())
                    : new ParallelAggregate<>(input,
                            in -> new VectorGroupedAggregate(in, a.keys(), a.aggregates(), size), config.threads());
        }
        if (config.threads() > 1 && plan instanceof Plan.Sort s && streams(s.input())) {
            return new ParallelSort(pipeline(s.input(), config), (in, keys) -> new VectorSort(in, keys, size),
                    s.keys(), size, config.threads());
        }
        if (config.threads() > 1 && plan instanceof Plan.Limit l && l.input() instanceof Plan.Sort s
                && streams(s.input())) {
            return new VectorLimit(new ParallelSort(pipeline(s.input(), config),
                    (in, keys) -> new VectorTopN(in, keys, l.count(), size), s.keys(), size, config.threads()), l.count());
        }
        return switch (plan) {
            case Plan.Scan s -> {
                VectorOperator scan = new VectorScan(cut(s.table(), size));
                yield s.columns().isEmpty() ? scan : new VectorProject(scan, s.columns(), refs(s.columns()));
            }
            case Plan.FileScan s -> fileScan(s, null, config);
            case Plan.Filter f when f.input() instanceof Plan.FileScan s ->
                    new VectorFilter(fileScan(s, f.predicate(), config), f.predicate());
            case Plan.Filter f -> new VectorFilter(vector(f.input(), config), f.predicate());
            case Plan.Project p -> new VectorProject(vector(p.input(), config), p.names(), p.expressions());
            case Plan.Aggregation a -> a.keys().isEmpty()
                    ? new VectorAggregate(vector(a.input(), config), a.aggregates())
                    : new VectorGroupedAggregate(vector(a.input(), config), a.keys(), a.aggregates(), size);
            case Plan.Sort s -> new VectorSort(vector(s.input(), config), s.keys(), size);
            case Plan.Limit l when l.input() instanceof Plan.Sort s ->
                    new VectorTopN(vector(s.input(), config), s.keys(), l.count(), size);
            case Plan.Limit l -> new VectorLimit(vector(l.input(),
                    streams(l.input()) ? config.threads(1) : config), l.count());
            case Plan.Join j -> new VectorHashJoin(vector(j.probe(), config), vector(j.build(), config),
                    j.probeKeys(), j.buildKeys(), size, j.left());
        };
    }

    /** Whether rows flow straight from a scan. */
    private static boolean streams(Plan plan) {
        return switch (plan) {
            case Plan.Scan s -> true;
            case Plan.FileScan s -> true;
            case Plan.Filter f -> streams(f.input());
            case Plan.Project p -> streams(p.input());
            case Plan.Join j -> streams(j.probe());
            default -> false;
        };
    }

    /** The same operators as vector(), for a plan that streams. */
    private Pipeline pipeline(Plan plan, ExecConfig config) {
        int size = config.batchSize();
        return switch (plan) {
            case Plan.Scan s -> {
                Pipeline scan = Pipeline.over(cut(s.table(), size), config.morselRows());
                yield s.columns().isEmpty() ? scan
                        : scan.then(in -> new VectorProject(in, s.columns(), refs(s.columns())));
            }
            case Plan.FileScan s -> filePipeline(s, null, config);
            case Plan.Filter f -> (f.input() instanceof Plan.FileScan s ? filePipeline(s, f.predicate(), config)
                    : pipeline(f.input(), config)).then(in -> new VectorFilter(in, f.predicate()));
            case Plan.Project p -> pipeline(p.input(), config)
                    .then(in -> new VectorProject(in, p.names(), p.expressions()));
            case Plan.Join j -> pipeline(j.probe(), config)
                    .join(vector(j.build(), config), j.probeKeys(), j.buildKeys(), size, j.left());
            default -> throw new IllegalArgumentException("not a streaming plan: " + plan);
        };
    }

    private static Pipeline filePipeline(Plan.FileScan s, Expr predicate, ExecConfig config) {
        return Pipeline.over(s.file(), s.schema().names(), config.zoneMaps() ? predicate : null, config.batchSize());
    }

    private RowOperator row(Plan plan, ExecConfig config) {
        return switch (plan) {
            case Plan.Scan s -> {
                InMemoryTable table = cut(s.table(), config.batchSize());
                RowOperator scan = config.engine() == EngineKind.ROW_BOXED
                        ? new BoxedRowScan(table) : new RowScan(table);
                yield s.columns().isEmpty() ? scan : new RowSelect(scan, s.columns(), s.columns());
            }
            case Plan.FileScan s -> rowFileScan(s, null, config);
            case Plan.Filter f when f.input() instanceof Plan.FileScan s ->
                    new RowFilter(rowFileScan(s, f.predicate(), config), f.predicate());
            case Plan.Filter f -> new RowFilter(row(f.input(), config), f.predicate());
            case Plan.Project p -> columnsOnly(p.expressions())
                    ? new RowSelect(row(p.input(), config), p.names(), sources(p.expressions()))
                    : new RowProject(row(p.input(), config), p.names(), p.expressions());
            case Plan.Aggregation a -> a.keys().isEmpty()
                    ? new RowAggregate(row(a.input(), config), a.aggregates())
                    : new RowGroupedAggregate(row(a.input(), config), a.keys(), a.aggregates());
            case Plan.Sort s -> new RowSort(row(s.input(), config), s.keys());
            case Plan.Limit l when l.input() instanceof Plan.Sort s ->
                    new RowTopN(row(s.input(), config), s.keys(), l.count());
            case Plan.Limit l -> new RowLimit(row(l.input(), config), l.count());
            case Plan.Join j -> new RowHashJoin(row(j.probe(), config), row(j.build(), config),
                    j.probeKeys(), j.buildKeys(), j.left());
        };
    }

    /** Prunes only by a filter directly above the scan. */
    private static VectorFileScan fileScan(Plan.FileScan s, Expr predicate, ExecConfig config) {
        return new VectorFileScan(s.file(), s.schema().names(), config.zoneMaps() ? predicate : null,
                config.batchSize());
    }

    private static RowFileScan rowFileScan(Plan.FileScan s, Expr predicate, ExecConfig config) {
        return new RowFileScan(fileScan(s, predicate, config), config.engine() == EngineKind.ROW_BOXED);
    }

    /** Recuts a table once per batch size, then reuses it. */
    private InMemoryTable cut(InMemoryTable table, int size) {
        return cuts.computeIfAbsent(table, t -> new HashMap<>())
                .computeIfAbsent(size, table::withBatchSize);
    }

    /** Picking columns needs no evaluation, so nothing gets boxed. */
    private static boolean columnsOnly(List<Expr> expressions) {
        return expressions.stream().allMatch(e -> e instanceof Expr.ColumnRef);
    }

    private static List<String> sources(List<Expr> expressions) {
        List<String> out = new ArrayList<>(expressions.size());
        expressions.forEach(e -> out.add(((Expr.ColumnRef) e).name()));
        return out;
    }

    private static List<Expr> refs(List<String> columns) {
        List<Expr> out = new ArrayList<>(columns.size());
        columns.forEach(name -> out.add(Expr.col(name)));
        return out;
    }

    /** DECIMAL leaves the engine as an exact BigDecimal. */
    private static Object boxed(Object value, Field field) {
        return value instanceof Long l && field.type() == DataType.DECIMAL ? Decimals.toBigDecimal(l, field.scale())
                : value;
    }

    private static QueryResult drain(VectorOperator op) {
        List<List<Object>> rows = new ArrayList<>();
        try (op) {
            op.open();
            VectorBatch batch;
            while ((batch = op.next()) != null) {
                for (int i = 0; i < batch.selectedCount(); i++) {
                    int row = batch.rowIndex(i);
                    List<Object> values = new ArrayList<>(batch.schema().size());
                    for (int c = 0; c < batch.schema().size(); c++) {
                        values.add(boxed(batch.column(c).valueAt(row), op.schema().field(c)));
                    }
                    rows.add(values);
                }
            }
        }
        return new QueryResult(op.schema(), rows);
    }

    private static QueryResult drain(RowOperator op) {
        List<List<Object>> rows = new ArrayList<>();
        try (op) {
            op.open();
            Row row;
            while ((row = op.next()) != null) {
                List<Object> values = new ArrayList<>(op.schema().size());
                for (int c = 0; c < op.schema().size(); c++) {
                    values.add(boxed(row.get(c), op.schema().field(c)));
                }
                rows.add(values);
            }
        }
        return new QueryResult(op.schema(), rows);
    }
}
