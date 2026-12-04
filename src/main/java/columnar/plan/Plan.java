package columnar.plan;

import columnar.exec.sort.SortKey;
import columnar.expr.Expr;
import columnar.storage.InMemoryTable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public sealed interface Plan {

    static Plan scan(InMemoryTable table) {
        return new Scan(table);
    }

    static Plan scan(InMemoryTable table, String... columns) {
        Plan scan = new Scan(table);
        return columns.length == 0 ? scan : scan.select(columns);
    }

    default Plan filter(Expr predicate) {
        return new Filter(this, predicate);
    }

    default Plan select(String... columns) {
        List<Expr> refs = new ArrayList<>(columns.length);
        for (String column : columns) {
            refs.add(Expr.col(column));
        }
        return new Project(this, Arrays.asList(columns), refs);
    }

    default Plan project(List<String> names, List<Expr> expressions) {
        return new Project(this, names, expressions);
    }

    default Plan aggregate(List<String> keys, List<columnar.exec.agg.Aggregate> aggregates) {
        return new Aggregate(this, keys, aggregates);
    }

    default Plan sort(SortKey... keys) {
        return new Sort(this, Arrays.asList(keys));
    }

    default Plan sort(List<SortKey> keys) {
        return new Sort(this, keys);
    }

    default Plan limit(long count) {
        return new Limit(this, count);
    }

    default Plan join(Plan build, String probeKey, String buildKey) {
        return new HashJoin(this, build, List.of(probeKey), List.of(buildKey));
    }

    default Plan join(Plan build, List<String> probeKeys, List<String> buildKeys) {
        return new HashJoin(this, build, probeKeys, buildKeys);
    }

    record Scan(InMemoryTable table) implements Plan {
        public Scan {
            require(table != null, "a scan needs a table");
        }

        @Override
        public String toString() {
            return "Scan" + table.schema().names();
        }
    }

    record Filter(Plan input, Expr predicate) implements Plan {
        public Filter {
            require(input != null && predicate != null, "a filter needs an input and a predicate");
        }

        @Override
        public String toString() {
            return "Filter(" + predicate + ") <- " + input;
        }
    }

    record Project(Plan input, List<String> names, List<Expr> expressions) implements Plan {
        public Project {
            require(input != null && names != null && expressions != null,
                    "a projection needs an input, names and expressions");
            require(!expressions.isEmpty(), "a projection needs at least one expression");
            require(names.size() == expressions.size(),
                    names.size() + " names for " + expressions.size() + " expressions");
            names = List.copyOf(names);
            expressions = List.copyOf(expressions);
        }

        public boolean onlyColumns() {
            return expressions.stream().allMatch(e -> e instanceof Expr.ColumnRef);
        }

        @Override
        public String toString() {
            return "Project" + expressions + " <- " + input;
        }
    }

    record Aggregate(Plan input, List<String> keys, List<columnar.exec.agg.Aggregate> aggregates)
            implements Plan {
        public Aggregate {
            require(input != null && keys != null && aggregates != null,
                    "an aggregate needs an input, keys and functions");
            require(!aggregates.isEmpty(), "an aggregate needs at least one function");
            keys = List.copyOf(keys);
            aggregates = List.copyOf(aggregates);
        }

        @Override
        public String toString() {
            return "Aggregate" + keys + aggregates + " <- " + input;
        }
    }

    record Sort(Plan input, List<SortKey> keys) implements Plan {
        public Sort {
            require(input != null && keys != null, "a sort needs an input and keys");
            require(!keys.isEmpty(), "a sort needs at least one key");
            keys = List.copyOf(keys);
        }

        @Override
        public String toString() {
            return "Sort" + keys + " <- " + input;
        }
    }

    record Limit(Plan input, long count) implements Plan {
        public Limit {
            require(input != null, "a limit needs an input");
            require(count >= 0, "a limit cannot be negative: " + count);
        }

        @Override
        public String toString() {
            return "Limit(" + count + ") <- " + input;
        }
    }

    record HashJoin(Plan probe, Plan build, List<String> probeKeys, List<String> buildKeys) implements Plan {
        public HashJoin {
            require(probe != null && build != null && probeKeys != null && buildKeys != null,
                    "a join needs two inputs and their keys");
            require(!probeKeys.isEmpty() && probeKeys.size() == buildKeys.size(),
                    "a join needs matching key lists, got " + probeKeys + " and " + buildKeys);
            probeKeys = List.copyOf(probeKeys);
            buildKeys = List.copyOf(buildKeys);
        }

        @Override
        public String toString() {
            return "HashJoin(" + probeKeys + " = " + buildKeys + ") <- [" + probe + "] x [" + build + "]";
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException(message);
        }
    }
}
