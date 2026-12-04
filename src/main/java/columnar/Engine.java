package columnar;

import columnar.exec.row.BoxedRowScan;
import columnar.exec.row.Row;
import columnar.exec.row.RowAggregate;
import columnar.exec.row.RowFilter;
import columnar.exec.row.RowGroupedAggregate;
import columnar.exec.row.RowHashJoin;
import columnar.exec.row.RowLimit;
import columnar.exec.row.RowOperator;
import columnar.exec.row.RowProject;
import columnar.exec.row.RowScan;
import columnar.exec.row.RowSelect;
import columnar.exec.row.RowSort;
import columnar.exec.vec.VectorAggregate;
import columnar.exec.vec.VectorFilter;
import columnar.exec.vec.VectorGroupedAggregate;
import columnar.exec.vec.VectorHashJoin;
import columnar.exec.vec.VectorLimit;
import columnar.exec.vec.VectorOperator;
import columnar.exec.vec.VectorProject;
import columnar.exec.vec.VectorScan;
import columnar.exec.vec.VectorSort;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.vector.VectorBatch;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

public final class Engine {

    private final Map<InMemoryTable, Map<Integer, InMemoryTable>> rebatched = new WeakHashMap<>();

    public QueryResult execute(Plan plan, ExecConfig config) {
        return config.engine().isRow()
                ? drain(compileRow(plan, config))
                : drain(compileVector(plan, config));
    }

    public RowOperator compileRow(Plan plan, ExecConfig config) {
        if (!config.engine().isRow()) {
            throw new IllegalArgumentException(config.engine() + " is not a row engine");
        }
        requireSingleThread(config);
        return row(plan, config);
    }

    public VectorOperator compileVector(Plan plan, ExecConfig config) {
        if (config.engine() != EngineKind.VECTOR) {
            throw new IllegalArgumentException(config.engine() + " is not the vector engine");
        }
        requireSingleThread(config);
        return vector(plan, config);
    }

    private static void requireSingleThread(ExecConfig config) {
        if (config.threads() != 1) {
            throw new UnsupportedOperationException(
                    "parallel execution is not built yet, asked for " + config.threads() + " threads");
        }
    }

    private RowOperator row(Plan plan, ExecConfig config) {
        return switch (plan) {
            case Plan.Scan scan -> {
                InMemoryTable table = batched(scan.table(), config.batchSize());
                yield config.engine() == EngineKind.ROW_BOXED ? new BoxedRowScan(table) : new RowScan(table);
            }
            case Plan.Filter filter -> new RowFilter(row(filter.input(), config), filter.predicate());
            case Plan.Project project -> project.onlyColumns()
                    ? new RowSelect(row(project.input(), config), project.names(), sources(project))
                    : new RowProject(row(project.input(), config), project.names(), project.expressions());
            case Plan.Aggregate aggregate -> aggregate.keys().isEmpty()
                    ? new RowAggregate(row(aggregate.input(), config), aggregate.aggregates())
                    : new RowGroupedAggregate(row(aggregate.input(), config), aggregate.keys(),
                            aggregate.aggregates());
            case Plan.Sort sort -> new RowSort(row(sort.input(), config), sort.keys());
            case Plan.Limit limit -> new RowLimit(row(limit.input(), config), limit.count());
            case Plan.HashJoin join -> new RowHashJoin(row(join.probe(), config), row(join.build(), config),
                    join.probeKeys(), join.buildKeys());
        };
    }

    private VectorOperator vector(Plan plan, ExecConfig config) {
        int batchSize = config.batchSize();
        return switch (plan) {
            case Plan.Scan scan -> new VectorScan(batched(scan.table(), batchSize));
            case Plan.Filter filter -> new VectorFilter(vector(filter.input(), config), filter.predicate());
            case Plan.Project project ->
                    new VectorProject(vector(project.input(), config), project.names(), project.expressions());
            case Plan.Aggregate aggregate -> aggregate.keys().isEmpty()
                    ? new VectorAggregate(vector(aggregate.input(), config), aggregate.aggregates())
                    : new VectorGroupedAggregate(vector(aggregate.input(), config), aggregate.keys(),
                            aggregate.aggregates(), batchSize);
            case Plan.Sort sort -> new VectorSort(vector(sort.input(), config), sort.keys(), batchSize);
            case Plan.Limit limit -> new VectorLimit(vector(limit.input(), config), limit.count());
            case Plan.HashJoin join -> new VectorHashJoin(vector(join.probe(), config),
                    vector(join.build(), config), join.probeKeys(), join.buildKeys(), batchSize);
        };
    }

    private static List<String> sources(Plan.Project project) {
        List<String> names = new ArrayList<>(project.expressions().size());
        for (Expr expr : project.expressions()) {
            names.add(((Expr.ColumnRef) expr).name());
        }
        return names;
    }

    private synchronized InMemoryTable batched(InMemoryTable table, int batchSize) {
        if (table.isBatchedAt(batchSize)) {
            return table;
        }
        return rebatched.computeIfAbsent(table, t -> new HashMap<>())
                .computeIfAbsent(batchSize, table::rebatch);
    }

    private static QueryResult drain(RowOperator op) {
        List<List<Object>> rows = new ArrayList<>();
        try (op) {
            op.open();
            int width = op.schema().size();
            Row row;
            while ((row = op.next()) != null) {
                List<Object> values = new ArrayList<>(width);
                for (int c = 0; c < width; c++) {
                    values.add(row.get(c));
                }
                rows.add(values);
            }
        }
        return new QueryResult(op.schema(), rows);
    }

    private static QueryResult drain(VectorOperator op) {
        List<List<Object>> rows = new ArrayList<>();
        try (op) {
            op.open();
            int width = op.schema().size();
            VectorBatch batch;
            while ((batch = op.next()) != null) {
                for (int i = 0; i < batch.selectedCount(); i++) {
                    int r = batch.rowIndex(i);
                    List<Object> values = new ArrayList<>(width);
                    for (int c = 0; c < width; c++) {
                        values.add(batch.column(c).valueAt(r));
                    }
                    rows.add(values);
                }
            }
        }
        return new QueryResult(op.schema(), rows);
    }
}
