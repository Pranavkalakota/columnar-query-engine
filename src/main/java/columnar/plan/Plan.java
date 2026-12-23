package columnar.plan;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.Expr;
import columnar.storage.InMemoryTable;
import columnar.storage.RowGroupFile;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** A logical plan: what to compute, not how. */
public sealed interface Plan {

    /** This node's output columns; also validates the node. */
    Schema schema();

    /** Reads a table; with no columns named, all of them. */
    static Plan scan(InMemoryTable table, String... columns) {
        return checked(new Scan(table, List.of(columns)));
    }

    /** Reads an open file, which must outlive the query. */
    static Plan scan(RowGroupFile file, String... columns) {
        return checked(new FileScan(file, List.of(columns)));
    }

    default Plan filter(Expr predicate) {
        return checked(new Filter(this, predicate));
    }

    default Plan project(List<String> names, List<Expr> expressions) {
        return checked(new Project(this, names, expressions));
    }

    /** Keeps only the named columns, in the order given. */
    default Plan select(String... columns) {
        List<Expr> refs = new ArrayList<>(columns.length);
        for (String column : columns) {
            refs.add(Expr.col(column));
        }
        return project(Arrays.asList(columns), refs);
    }

    /** Ungrouped when keys is empty, which always yields one row. */
    default Plan aggregate(List<String> keys, List<Aggregate> aggregates) {
        return checked(new Aggregation(this, keys, aggregates));
    }

    default Plan sort(SortKey... keys) {
        return sort(Arrays.asList(keys));
    }

    default Plan sort(List<SortKey> keys) {
        return checked(new Sort(this, keys));
    }

    default Plan limit(long count) {
        return checked(new Limit(this, count));
    }

    /** Inner equi-join; this side probes, the other is built. */
    default Plan join(Plan build, List<String> probeKeys, List<String> buildKeys) {
        return checked(new Join(this, build, probeKeys, buildKeys));
    }

    /** Left equi-join; every row of this side survives. */
    default Plan leftJoin(Plan build, List<String> probeKeys, List<String> buildKeys) {
        return checked(new Join(this, build, probeKeys, buildKeys, true));
    }

    private static Plan checked(Plan plan) {
        plan.schema();
        return plan;
    }

    record Scan(InMemoryTable table, List<String> columns) implements Plan {
        public Scan {
            columns = List.copyOf(columns);
        }

        @Override
        public Schema schema() {
            return columns.isEmpty() ? table.schema() : table.schema().project(columns);
        }
    }

    record FileScan(RowGroupFile file, List<String> columns) implements Plan {
        public FileScan {
            columns = List.copyOf(columns);
        }

        @Override
        public Schema schema() {
            return columns.isEmpty() ? file.schema() : file.schema().project(columns);
        }
    }

    record Filter(Plan input, Expr predicate) implements Plan {
        @Override
        public Schema schema() {
            Schema schema = input.schema();
            DataType type = predicate.type(schema);
            if (type != DataType.BOOLEAN) {
                throw new IllegalArgumentException("a filter needs a boolean predicate, got " + type);
            }
            return schema;
        }
    }

    record Project(Plan input, List<String> names, List<Expr> expressions) implements Plan {
        public Project {
            names = List.copyOf(names);
            expressions = List.copyOf(expressions);
            if (names.size() != expressions.size()) {
                throw new IllegalArgumentException(names.size() + " names for " + expressions.size() + " expressions");
            }
        }

        @Override
        public Schema schema() {
            Schema in = input.schema();
            List<Field> fields = new ArrayList<>();
            for (int i = 0; i < names.size(); i++) {
                fields.add(Field.of(names.get(i), expressions.get(i).type(in)));
            }
            return Schema.of(fields);
        }
    }

    record Aggregation(Plan input, List<String> keys, List<Aggregate> aggregates) implements Plan {
        public Aggregation {
            keys = List.copyOf(keys);
            aggregates = List.copyOf(aggregates);
            if (aggregates.isEmpty()) {
                throw new IllegalArgumentException("an aggregation needs at least one function");
            }
        }

        @Override
        public Schema schema() {
            Schema in = input.schema();
            List<Field> fields = new ArrayList<>();
            for (String key : keys) {
                fields.add(in.field(in.requireIndexOf(key)));
            }
            for (Aggregate aggregate : aggregates) {
                fields.add(Field.of(aggregate.name(), aggregate.resultType(in)));
            }
            return Schema.of(fields);
        }
    }

    record Sort(Plan input, List<SortKey> keys) implements Plan {
        public Sort {
            keys = List.copyOf(keys);
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("a sort needs at least one key");
            }
        }

        @Override
        public Schema schema() {
            Schema schema = input.schema();
            keys.forEach(key -> schema.requireIndexOf(key.column()));
            return schema;
        }
    }

    record Limit(Plan input, long count) implements Plan {
        public Limit {
            if (count < 0) {
                throw new IllegalArgumentException("a limit cannot be negative: " + count);
            }
        }

        @Override
        public Schema schema() {
            return input.schema();
        }
    }

    /** Left keeps every probe row, padding misses with NULLs. */
    record Join(Plan probe, Plan build, List<String> probeKeys, List<String> buildKeys, boolean left)
            implements Plan {
        public Join(Plan probe, Plan build, List<String> probeKeys, List<String> buildKeys) {
            this(probe, build, probeKeys, buildKeys, false);
        }

        public Join {
            probeKeys = List.copyOf(probeKeys);
            buildKeys = List.copyOf(buildKeys);
            if (probeKeys.isEmpty() || probeKeys.size() != buildKeys.size()) {
                throw new IllegalArgumentException("a join needs matching key lists");
            }
        }

        @Override
        public Schema schema() {
            Schema left = probe.schema();
            Schema right = build.schema();
            probeKeys.forEach(left::requireIndexOf);
            buildKeys.forEach(right::requireIndexOf);
            List<Field> fields = new ArrayList<>(left.fields());
            for (Field f : right.fields()) {
                fields.add(this.left ? Field.of(f.name(), f.type()) : f);
            }
            return Schema.of(fields);
        }

        /** The same join over other inputs. */
        public Join over(Plan probe, Plan build) {
            return new Join(probe, build, probeKeys, buildKeys, left);
        }
    }
}
