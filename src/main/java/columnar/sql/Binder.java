package columnar.sql;

import columnar.catalog.Catalog;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.sql.Ast.Node;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Resolves a parsed SELECT against a catalog into a plan. */
public final class Binder {

    /** The plan, and whether the query asked to be explained. */
    public record Bound(Plan plan, boolean explain) {
    }

    /** One FROM table; internal names are unique across the query. */
    private record Source(String alias, InMemoryTable table, Ast.TableRef ref, List<String> internal) {
    }

    /** A WHERE or ON conjunct, translated, with the tables it reads. */
    private record Conjunct(Node node, Expr expr, Set<Integer> sources) {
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
        List<Ast.SelectItem> items = expandStars(select.items());
        return new Bound(finish(plan, select, items, node -> null), select.explain());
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

    /** Pushes single-table conjuncts down, joins on equalities, filters the rest. */
    private Plan joinAll(Ast.Select select) {
        List<Node> nodes = new ArrayList<>();
        split(select.where(), nodes);
        clause = "WHERE";
        select.joins().forEach(j -> split(j.on(), nodes));
        List<Field> all = new ArrayList<>();
        List<Plan> plans = new ArrayList<>();
        for (Source source : sources) {
            Plan scan = scan(source);
            plans.add(scan);
            all.addAll(scan.schema().fields());
        }
        Schema combined = Schema.of(all);
        List<Conjunct> pending = new ArrayList<>();
        for (Node node : nodes) {
            Expr expr = translate(node, combined, n -> null);
            requireBoolean(expr, combined, node);
            Set<Integer> read = new LinkedHashSet<>();
            columns(expr, read);
            if (read.size() == 1) {
                int only = read.iterator().next();
                plans.set(only, plans.get(only).filter(expr));
            } else {
                pending.add(new Conjunct(node, expr, read));
            }
        }
        Set<Integer> joined = new LinkedHashSet<>(List.of(0));
        Plan plan = plans.get(0);
        while (joined.size() < sources.size()) {
            plan = joinNext(plan, plans, joined, pending);
        }
        for (Conjunct c : pending) {
            plan = plan.filter(c.expr());
        }
        return plan;
    }

    private Plan joinNext(Plan plan, List<Plan> plans, Set<Integer> joined, List<Conjunct> pending) {
        for (int next = 0; next < sources.size(); next++) {
            if (joined.contains(next)) {
                continue;
            }
            List<String> probe = new ArrayList<>();
            List<String> build = new ArrayList<>();
            List<Conjunct> used = new ArrayList<>();
            for (Conjunct c : pending) {
                if (c.expr() instanceof Expr.Binary b && b.op() == BinaryOp.EQUAL
                        && b.left() instanceof Expr.ColumnRef l && b.right() instanceof Expr.ColumnRef r) {
                    int ls = sourceOf.get(l.name().toLowerCase(Locale.ROOT));
                    int rs = sourceOf.get(r.name().toLowerCase(Locale.ROOT));
                    if (joined.contains(ls) && rs == next || joined.contains(rs) && ls == next) {
                        Expr.ColumnRef mine = ls == next ? l : r;
                        Expr.ColumnRef theirs = ls == next ? r : l;
                        requireSameType(plan.schema(), theirs, plans.get(next).schema(), mine, c.node());
                        probe.add(theirs.name());
                        build.add(mine.name());
                        used.add(c);
                    }
                }
            }
            if (!probe.isEmpty()) {
                pending.removeAll(used);
                joined.add(next);
                return plan.join(plans.get(next), probe, build);
            }
        }
        Source stuck = sources.stream().filter(s -> !joined.contains(sources.indexOf(s))).findFirst().orElseThrow();
        throw SqlException.at(stuck.ref().pos(), "no equality condition joins '" + stuck.alias()
                + "' to the tables before it; cross joins are not supported");
    }

    private static void requireSameType(Schema ls, Expr.ColumnRef l, Schema rs, Expr.ColumnRef r, Node at) {
        DataType lt = l.type(ls);
        DataType rt = r.type(rs);
        if (lt != rt) {
            throw SqlException.at(at.pos(), "join keys " + l.name() + " (" + lt + ") and " + r.name() + " (" + rt
                    + ") have different types");
        }
    }

    private static void split(Node node, List<Node> out) {
        if (node instanceof Ast.Binary b && b.op() == BinaryOp.AND) {
            split(b.left(), out);
            split(b.right(), out);
        } else if (node != null) {
            out.add(node);
        }
    }

    /** Collects which FROM tables an expression reads. */
    private void columns(Expr expr, Set<Integer> out) {
        switch (expr) {
            case Expr.ColumnRef c -> out.add(sourceOf.get(c.name().toLowerCase(Locale.ROOT)));
            case Expr.Literal l -> { }
            case Expr.Unary u -> columns(u.input(), out);
            case Expr.Binary b -> {
                columns(b.left(), out);
                columns(b.right(), out);
            }
            case Expr.Case c -> {
                c.whens().forEach(w -> {
                    columns(w.condition(), out);
                    columns(w.value(), out);
                });
                if (c.otherwise() != null) {
                    columns(c.otherwise(), out);
                }
            }
            case Expr.In in -> columns(in.input(), out);
            case Expr.Like like -> columns(like.input(), out);
        }
    }

    private List<Ast.SelectItem> expandStars(List<Ast.SelectItem> items) {
        List<Ast.SelectItem> out = new ArrayList<>();
        for (Ast.SelectItem item : items) {
            if (!(item.expr() instanceof Ast.Star star)) {
                out.add(item);
                continue;
            }
            boolean found = false;
            for (Source s : sources) {
                if (star.table() == null || s.alias().equalsIgnoreCase(star.table())) {
                    found = true;
                    List<String> names = s.table().schema().names();
                    for (int i = 0; i < names.size(); i++) {
                        out.add(new Ast.SelectItem(new Ast.Column(s.alias(), names.get(i), star.pos()),
                                s.internal().get(i)));
                    }
                }
            }
            if (!found) {
                throw SqlException.at(star.pos(), "unknown table '" + star.table() + "'");
            }
        }
        return out;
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
            exprs.add(translate(item.expr(), input.schema(), scope));
            names.add(item.alias() != null ? item.alias()
                    : item.expr() instanceof Ast.Column c ? c.name() : "col" + (names.size() + 1));
        }
        Plan plan = input.project(names, exprs);
        return select.limit() == null ? plan : plan.limit(select.limit());
    }

}
