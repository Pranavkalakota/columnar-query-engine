package columnar.cli;

import columnar.catalog.Catalog;
import columnar.plan.Plan;
import columnar.plan.optimizer.Estimates;
import java.util.List;

/** Prints a plan as an indented tree with row estimates. */
public final class PlanPrinter {

    private PlanPrinter() {
    }

    public static String print(Plan plan, Catalog catalog) {
        StringBuilder out = new StringBuilder();
        print(plan, catalog, 0, out);
        return out.toString();
    }

    private static void print(Plan plan, Catalog catalog, int depth, StringBuilder out) {
        out.append("  ".repeat(depth));
        switch (plan) {
            case Plan.Scan s -> {
                String name = catalog.nameOf(s.table());
                out.append(name == null && s.table().rowCount() == 0 ? "Empty" : "Scan " + (name == null ? "table" : name))
                        .append(' ').append(s.columns().isEmpty() ? s.table().schema().size() + " columns" : s.columns())
                        .append(String.format(" (%,d rows)", s.table().rowCount())).append('\n');
            }
            case Plan.FileScan f -> out.append("FileScan ").append(catalog.nameOf(f.file()) == null ? ""
                    : catalog.nameOf(f.file()) + " ").append(f.columns().isEmpty()
                    ? f.file().schema().size() + " columns" : f.columns())
                    .append(String.format(" (%,d rows)", Estimates.rows(f))).append('\n');
            case Plan.Filter f -> line(out, (f.input() instanceof Plan.FileScan ? "Filter, zone maps "
                    : "Filter ") + f.predicate(), f, List.of(f.input()), catalog, depth);
            case Plan.Project p -> {
                StringBuilder items = new StringBuilder();
                for (int i = 0; i < p.names().size(); i++) {
                    String expr = p.expressions().get(i).toString();
                    items.append(i == 0 ? "" : ", ").append(expr.equals(p.names().get(i)) ? expr
                            : expr + " AS " + p.names().get(i));
                }
                line(out, "Project " + items, p, List.of(p.input()), catalog, depth);
            }
            case Plan.Aggregation a -> line(out, "Aggregate keys=" + a.keys() + " " + a.aggregates(), a,
                    List.of(a.input()), catalog, depth);
            case Plan.Sort s -> line(out, "Sort " + s.keys(), s, List.of(s.input()), catalog, depth);
            case Plan.Limit l when l.input() instanceof Plan.Sort s -> line(out, "TopN " + l.count() + " " + s.keys(),
                    l, List.of(s.input()), catalog, depth);
            case Plan.Limit l -> line(out, "Limit " + l.count(), l, List.of(l.input()), catalog, depth);
            case Plan.Join j -> line(out, (j.left() ? "LeftHashJoin " : "HashJoin ") + j.probeKeys() + " = "
                    + j.buildKeys(), j,
                    List.of(j.probe(), j.build()), catalog, depth);
        }
    }

    private static void line(StringBuilder out, String text, Plan plan, List<Plan> inputs, Catalog catalog, int depth) {
        out.append(text).append(String.format(" (~%,d rows)", Estimates.rows(plan))).append('\n');
        for (Plan input : inputs) {
            print(input, catalog, depth + 1, out);
        }
    }
}
