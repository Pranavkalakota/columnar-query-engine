package columnar.sql;

import columnar.catalog.Catalog;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.sql.Ast.Node;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Resolves a parsed SELECT against a catalog into a plan. */
public final class Binder {

    /** The plan, and whether the query asked to be explained. */
    public record Bound(Plan plan, boolean explain) {
    }

    /** One FROM table; internal names are unique across the query. */
    private record Source(String alias, InMemoryTable table, Ast.TableRef ref, List<String> internal) {
    }

    private final Catalog catalog;
    private final List<Source> sources = new ArrayList<>();
    private final Map<String, Integer> sourceOf = new HashMap<>();
    private String clause = "WHERE";

    private Binder(Catalog catalog) {
        this.catalog = catalog;
    }

    public static Bound bind(String sql, Catalog catalog) {
        return bind(Parser.parse(sql), catalog);
    }

    public static Bound bind(Ast.Select select, Catalog catalog) {
        return new Binder(catalog).select(select);
    }

    private Bound select(Ast.Select select) {
        addSources(select);
        Plan plan = joinAll(select);
        return new Bound(finish(plan, select, select.items(), node -> null), select.explain());
    }

    // ---- FROM and joins

    private void addSources(Ast.Select select) {
        List<Ast.TableRef> refs = new ArrayList<>();
        refs.add(select.from());
        select.joins().forEach(j -> refs.add(j.table()));
        Map<String, Integer> counts = new HashMap<>();
        for (Ast.TableRef ref : refs) {
            InMemoryTable table = catalog.table(ref.name());
            if (table == null) {
                throw SqlException.at(ref.pos(), "unknown table '" + ref.name() + "'");
            }
            String alias = ref.alias() == null ? ref.name() : ref.alias();
            if (sources.stream().anyMatch(s -> s.alias().equalsIgnoreCase(alias))) {
                throw SqlException.at(ref.pos(), "table name '" + alias + "' is used twice; give one an alias");
            }
            sources.add(new Source(alias, table, ref, List.of()));
            table.schema().names().forEach(n -> counts.merge(n.toLowerCase(Locale.ROOT), 1, Integer::sum));
        }
        for (int i = 0; i < sources.size(); i++) {
            Source s = sources.get(i);
            List<String> internal = new ArrayList<>();
            for (String name : s.table().schema().names()) {
                String unique = counts.get(name.toLowerCase(Locale.ROOT)) == 1 ? name : s.alias() + "." + name;
                internal.add(unique);
                sourceOf.put(unique.toLowerCase(Locale.ROOT), i);
            }
            sources.set(i, new Source(s.alias(), s.table(), s.ref(), List.copyOf(internal)));
        }
    }

    private Plan scan(Source source) {
        Plan scan = Plan.scan(source.table());
        List<String> names = source.table().schema().names();
        if (names.equals(source.internal())) {
            return scan;
        }
        return scan.project(source.internal(), names.stream().<Expr>map(Expr::col).toList());
    }

    /** Filters the one table on every WHERE conjunct. */
    private Plan joinAll(Ast.Select select) {
        if (sources.size() > 1) {
            throw SqlException.at(sources.get(1).ref().pos(), "joins are not supported");
        }
        List<Node> nodes = new ArrayList<>();
        split(select.where(), nodes);
        clause = "WHERE";
        Plan plan = scan(sources.get(0));
        for (Node node : nodes) {
            Expr expr = translate(node, plan.schema(), n -> null);
            requireBoolean(expr, plan.schema(), node);
            plan = plan.filter(expr);
        }
        return plan;
    }

    private static void split(Node node, List<Node> out) {
        if (node instanceof Ast.Binary b && b.op() == BinaryOp.AND) {
            split(b.left(), out);
            split(b.right(), out);
        } else if (node != null) {
            out.add(node);
        }
    }

    /** A column's internal name, or an error naming what went wrong. */
    private String resolve(Ast.Column c) {
        List<String> hits = new ArrayList<>();
        List<String> where = new ArrayList<>();
        boolean tableFound = c.table() == null;
        for (Source s : sources) {
            if (c.table() != null && !s.alias().equalsIgnoreCase(c.table())) {
                continue;
            }
            tableFound = true;
            List<String> names = s.table().schema().names();
            for (int i = 0; i < names.size(); i++) {
                if (names.get(i).equalsIgnoreCase(c.name())) {
                    hits.add(s.internal().get(i));
                    where.add(s.alias());
                }
            }
        }
        if (!tableFound) {
            throw SqlException.at(c.pos(), "unknown table '" + c.table() + "'");
        }
        if (hits.isEmpty()) {
            throw SqlException.at(c.pos(), "unknown column '" + (c.table() == null ? "" : c.table() + ".") + c.name() + "'");
        }
        if (hits.size() > 1) {
            throw SqlException.at(c.pos(), "ambiguous column '" + c.name() + "': it is in " + String.join(" and ", where));
        }
        return hits.get(0);
    }


    // ---- expressions

    private Expr translate(Node node, Schema schema, ExprTranslator.Rewrite rewrite) {
        return new ExprTranslator(schema, this::resolve, clause, rewrite).translate(node);
    }

    private void requireBoolean(Expr expr, Schema schema, Node node) {
        DataType type = expr.type(schema);
        if (type != DataType.BOOLEAN) {
            throw SqlException.at(node.pos(), clause + " needs a boolean condition, got " + type);
        }
    }

    /** Projects the select list, then applies LIMIT. */
    private Plan finish(Plan input, Ast.Select select, List<Ast.SelectItem> items, ExprTranslator.Rewrite scope) {
        clause = "SELECT";
        List<String> names = new ArrayList<>();
        List<Expr> exprs = new ArrayList<>();
        for (Ast.SelectItem item : items) {
            if (item.expr() instanceof Ast.Star star) {
                throw SqlException.at(star.pos(), "* is not supported");
            }
            exprs.add(translate(item.expr(), input.schema(), scope));
            names.add(item.alias() != null ? item.alias()
                    : item.expr() instanceof Ast.Column c ? c.name() : "col" + (names.size() + 1));
        }
        Plan plan = input.project(names, exprs);
        return select.limit() == null ? plan : plan.limit(select.limit());
    }

}
