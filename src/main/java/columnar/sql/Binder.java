package columnar.sql;

import columnar.catalog.Catalog;
import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.plan.optimizer.Exprs;
import columnar.sql.Ast.Node;
import columnar.types.DataType;
import columnar.types.Field;
import columnar.types.Schema;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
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
    private record Source(String alias, Plan base, Schema schema, Ast.TableRef ref, List<String> internal) {
    }

    /** A WHERE or ON conjunct, translated. */
    private record Conjunct(Node node, Expr expr) {
    }

    private final Catalog catalog;
    private final List<Source> sources = new ArrayList<>();
    private final Map<String, Integer> sourceOf = new HashMap<>();
    private final Map<Ast.Call, String> aggregateNames = new IdentityHashMap<>();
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
        boolean aggregated = !select.groupBy().isEmpty() || select.having() != null
                || items.stream().anyMatch(i -> ExprTranslator.hasAggregate(i.expr()))
                || select.orderBy().stream().anyMatch(o -> ExprTranslator.hasAggregate(o.expr()));
        ExprTranslator.Rewrite scope = node -> null;
        if (aggregated) {
            Aggregated agg = aggregate(plan, select, items);
            plan = agg.plan();
            scope = agg.scope();
            if (select.having() != null) {
                clause = "HAVING";
                Expr having = translate(select.having(), plan.schema(), scope);
                requireBoolean(having, plan.schema(), select.having());
                plan = plan.filter(having);
            }
        }
        return new Bound(finish(plan, select, items, scope), select.explain());
    }

    private record Aggregated(Plan plan, ExprTranslator.Rewrite scope) {
    }

    // ---- FROM and joins

    private void addSources(Ast.Select select) {
        List<Ast.TableRef> refs = new ArrayList<>();
        refs.add(select.from());
        select.joins().forEach(j -> refs.add(j.table()));
        Map<String, Integer> counts = new HashMap<>();
        for (Ast.TableRef ref : refs) {
            Schema schema = catalog.schema(ref.name());
            if (schema == null) {
                throw SqlException.at(ref.pos(), "unknown table '" + ref.name() + "'");
            }
            String alias = ref.alias() == null ? ref.name() : ref.alias();
            if (sources.stream().anyMatch(s -> s.alias().equalsIgnoreCase(alias))) {
                throw SqlException.at(ref.pos(), "table name '" + alias + "' is used twice; give one an alias");
            }
            Plan base = catalog.file(ref.name()) != null ? Plan.scan(catalog.file(ref.name()))
                    : Plan.scan(catalog.table(ref.name()));
            sources.add(new Source(alias, base, schema, ref, List.of()));
            schema.names().forEach(n -> counts.merge(n.toLowerCase(Locale.ROOT), 1, Integer::sum));
        }
        for (int i = 0; i < sources.size(); i++) {
            Source s = sources.get(i);
            List<String> internal = new ArrayList<>();
            for (String name : s.schema().names()) {
                String unique = counts.get(name.toLowerCase(Locale.ROOT)) == 1 ? name : s.alias() + "." + name;
                internal.add(unique);
                sourceOf.put(unique.toLowerCase(Locale.ROOT), i);
            }
            sources.set(i, new Source(s.alias(), s.base(), s.schema(), s.ref(), List.copyOf(internal)));
        }
    }

    private Plan scan(Source source) {
        Plan scan = source.base();
        List<String> names = source.schema().names();
        if (names.equals(source.internal())) {
            return scan;
        }
        return scan.project(source.internal(), names.stream().<Expr>map(Expr::col).toList());
    }

    /** Joins on equalities; other filters go above, for the optimizer. */
    private Plan joinAll(Ast.Select select) {
        List<Node> nodes = new ArrayList<>();
        split(select.where(), nodes);
        clause = "WHERE";
        select.joins().stream().filter(j -> !j.left()).forEach(j -> split(j.on(), nodes));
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
            pending.add(new Conjunct(node, expr));
        }
        Set<Integer> joined = new LinkedHashSet<>(List.of(0));
        Plan plan = plans.get(0);
        // Inner joins may reorder, but never across a LEFT JOIN.
        for (int k = 1; k <= sources.size(); k++) {
            boolean left = k < sources.size() && select.joins().get(k - 1).left();
            if (k == sources.size() || left) {
                while (joined.size() < k) {
                    plan = joinNext(plan, plans, joined, pending, k);
                }
            }
            if (left) {
                plan = leftJoin(plan, plans, joined, select.joins().get(k - 1).on(), k, combined);
            }
        }
        Expr rest = null;
        for (Conjunct c : pending) {
            rest = rest == null ? c.expr() : rest.binary(BinaryOp.AND, c.expr());
        }
        return rest == null ? plan : plan.filter(rest);
    }

    /** Equalities key a LEFT JOIN; other conjuncts filter its table. */
    private Plan leftJoin(Plan plan, List<Plan> plans, Set<Integer> joined, Node on, int k, Schema combined) {
        clause = "ON";
        List<Node> nodes = new ArrayList<>();
        split(on, nodes);
        List<String> probe = new ArrayList<>();
        List<String> build = new ArrayList<>();
        Expr filter = null;
        for (Node node : nodes) {
            Expr expr = translate(node, combined, n -> null);
            requireBoolean(expr, combined, node);
            Set<Integer> reads = new HashSet<>();
            Exprs.columns(expr).forEach(c -> reads.add(sourceOf.get(c.toLowerCase(Locale.ROOT))));
            if (reads.stream().allMatch(s -> s == k)) {
                filter = filter == null ? expr : filter.binary(BinaryOp.AND, expr);
                continue;
            }
            if (expr instanceof Expr.Binary b && b.op() == BinaryOp.EQUAL
                    && b.left() instanceof Expr.ColumnRef l && b.right() instanceof Expr.ColumnRef r
                    && reads.contains(k) && reads.size() == 2
                    && reads.stream().filter(s -> s != k).allMatch(joined::contains)) {
                Expr.ColumnRef mine = sourceOf.get(l.name().toLowerCase(Locale.ROOT)) == k ? l : r;
                Expr.ColumnRef theirs = mine == l ? r : l;
                requireSameType(plan.schema(), theirs, plans.get(k).schema(), mine, node);
                DataType type = mine.type(plans.get(k).schema());
                if (type == DataType.DOUBLE || type == DataType.BOOLEAN) {
                    throw SqlException.at(node.pos(), "a LEFT JOIN cannot match on " + type + " columns");
                }
                probe.add(theirs.name());
                build.add(mine.name());
                continue;
            }
            throw SqlException.at(node.pos(), "a LEFT JOIN's ON can only equate its table's columns with earlier"
                    + " tables' or test its own columns");
        }
        Source source = sources.get(k);
        if (probe.isEmpty()) {
            throw SqlException.at(source.ref().pos(), "LEFT JOIN '" + source.alias()
                    + "' needs an equality with the tables before it");
        }
        clause = "WHERE";
        joined.add(k);
        return plan.leftJoin(filter == null ? plans.get(k) : plans.get(k).filter(filter), probe, build);
    }

    private Plan joinNext(Plan plan, List<Plan> plans, Set<Integer> joined, List<Conjunct> pending, int limit) {
        for (int next = 0; next < limit; next++) {
            if (joined.contains(next)) {
                continue;
            }
            List<String> probe = new ArrayList<>();
            List<String> build = new ArrayList<>();
            List<Conjunct> used = new ArrayList<>();
            Runnable mismatch = null;
            for (Conjunct c : pending) {
                if (c.expr() instanceof Expr.Binary b && b.op() == BinaryOp.EQUAL
                        && b.left() instanceof Expr.ColumnRef l && b.right() instanceof Expr.ColumnRef r) {
                    int ls = sourceOf.get(l.name().toLowerCase(Locale.ROOT));
                    int rs = sourceOf.get(r.name().toLowerCase(Locale.ROOT));
                    if (joined.contains(ls) && rs == next || joined.contains(rs) && ls == next) {
                        Expr.ColumnRef mine = ls == next ? l : r;
                        Expr.ColumnRef theirs = ls == next ? r : l;
                        DataType type = mine.type(plans.get(next).schema());
                        if (type != theirs.type(plan.schema())) {
                            Schema left = plan.schema();
                            Schema right = plans.get(next).schema();
                            mismatch = () -> requireSameType(left, theirs, right, mine, c.node());
                            continue;
                        }
                        if (type == DataType.DOUBLE || type == DataType.BOOLEAN) {
                            continue;
                        }
                        probe.add(theirs.name());
                        build.add(mine.name());
                        used.add(c);
                    }
                }
            }
            if (probe.isEmpty() && mismatch != null) {
                mismatch.run();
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
        Field lt = ls.field(ls.requireIndexOf(l.name()));
        Field rt = rs.field(rs.requireIndexOf(r.name()));
        if (lt.type() != rt.type() || lt.scale() != rt.scale()) {
            throw SqlException.at(at.pos(), "join keys " + l.name() + " (" + lt.typeName() + ") and " + r.name()
                    + " (" + rt.typeName() + ") have different types");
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
                    List<String> names = s.schema().names();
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

    /** A column's internal name, or an error saying why not. */
    private String resolve(Ast.Column c) {
        List<String> hits = new ArrayList<>();
        List<String> where = new ArrayList<>();
        boolean tableFound = c.table() == null;
        for (Source s : sources) {
            if (c.table() != null && !s.alias().equalsIgnoreCase(c.table())) {
                continue;
            }
            tableFound = true;
            List<String> names = s.schema().names();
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


    // ---- expressions, grouping and ordering

    private Expr translate(Node node, Schema schema, ExprTranslator.Rewrite rewrite) {
        return new ExprTranslator(schema, this::resolve, clause, rewrite).translate(node);
    }

    private void requireBoolean(Expr expr, Schema schema, Node node) {
        DataType type = expr.type(schema);
        if (type != DataType.BOOLEAN) {
            throw SqlException.at(node.pos(), clause + " needs a boolean condition, got " + type);
        }
    }

    private Aggregated aggregate(Plan input, Ast.Select select, List<Ast.SelectItem> items) {
        Schema in = input.schema();
        clause = "GROUP BY";
        List<Expr> keyExprs = new ArrayList<>();
        List<String> keyNames = new ArrayList<>();
        for (Node g : select.groupBy()) {
            Node target = groupTarget(g, items);
            if (ExprTranslator.hasAggregate(target)) {
                throw SqlException.at(g.pos(), "aggregate functions are not allowed in GROUP BY");
            }
            Expr key = translate(target, in, n -> null);
            if (!keyExprs.contains(key)) {
                keyExprs.add(key);
                keyNames.add(key instanceof Expr.ColumnRef c ? c.name() : "#key" + keyNames.size());
            }
        }
        Plan plan = input;
        if (keyExprs.stream().anyMatch(e -> !(e instanceof Expr.ColumnRef))) {
            List<String> names = new ArrayList<>(in.names());
            List<Expr> exprs = new ArrayList<>(in.names().stream().<Expr>map(Expr::col).toList());
            for (int k = 0; k < keyExprs.size(); k++) {
                if (!(keyExprs.get(k) instanceof Expr.ColumnRef)) {
                    names.add(keyNames.get(k));
                    exprs.add(keyExprs.get(k));
                }
            }
            plan = plan.project(names, exprs);
        }
        List<Ast.Call> calls = new ArrayList<>();
        items.forEach(i -> ExprTranslator.aggregateCalls(i.expr(), calls));
        if (select.having() != null) {
            ExprTranslator.aggregateCalls(select.having(), calls);
        }
        select.orderBy().forEach(o -> ExprTranslator.aggregateCalls(o.expr(), calls));
        List<Aggregate> aggregates = new ArrayList<>();
        for (Ast.Call call : calls) {
            Aggregate built = aggregateOf(call, in, "#agg" + aggregates.size());
            Aggregate same = aggregates.stream().filter(a -> a.function() == built.function()
                    && java.util.Objects.equals(a.input(), built.input())).findFirst().orElse(null);
            if (same == null) {
                aggregates.add(built);
            }
            aggregateNames.put(call, same == null ? built.name() : same.name());
        }
        if (aggregates.isEmpty()) {
            aggregates.add(Aggregate.countStar("#count"));
        }
        plan = plan.aggregate(keyNames, aggregates);
        ExprTranslator.Rewrite scope = node -> {
            if (node instanceof Ast.Call c && aggregateNames.containsKey(c)) {
                return Expr.col(aggregateNames.get(c));
            }
            if (node instanceof Ast.Literal || ExprTranslator.hasAggregate(node)) {
                return null;
            }
            int k = keyExprs.indexOf(translate(node, in, n -> null));
            if (k >= 0) {
                return Expr.col(keyNames.get(k));
            }
            if (node instanceof Ast.Column c) {
                throw SqlException.at(c.pos(), "column '" + c.name() + "' must appear in GROUP BY or in an aggregate function");
            }
            return null;
        };
        return new Aggregated(plan, scope);
    }

    private Aggregate aggregateOf(Ast.Call call, Schema in, String name) {
        if (call.distinct()) {
            throw SqlException.at(call.pos(), call.name() + "(DISTINCT ...) is not supported");
        }
        if (call.args().size() == 1 && call.args().get(0) instanceof Ast.Star star) {
            if (!call.name().equals("COUNT") || star.table() != null) {
                throw SqlException.at(star.pos(), "* is only allowed in COUNT(*)");
            }
            return Aggregate.countStar(name);
        }
        if (call.args().size() != 1) {
            throw SqlException.at(call.pos(), call.name() + " takes one argument, got " + call.args().size());
        }
        if (ExprTranslator.hasAggregate(call.args().get(0))) {
            throw SqlException.at(call.args().get(0).pos(), "aggregate functions cannot be nested");
        }
        String outer = clause;
        clause = call.name() + "()";
        Expr input = translate(call.args().get(0), in, n -> null);
        clause = outer;
        Aggregate aggregate = switch (call.name()) {
            case "SUM" -> Aggregate.sum(input, name);
            case "COUNT" -> Aggregate.count(input, name);
            case "AVG" -> Aggregate.avg(input, name);
            case "MIN" -> Aggregate.min(input, name);
            default -> Aggregate.max(input, name);
        };
        try {
            aggregate.resultType(in);
        } catch (IllegalArgumentException e) {
            throw SqlException.at(call.pos(), "type mismatch: " + e.getMessage());
        }
        return aggregate;
    }

    /** GROUP BY may use a select item's position or alias. */
    private Node groupTarget(Node g, List<Ast.SelectItem> items) {
        if (g instanceof Ast.Literal l && l.kind() == Ast.LiteralKind.INTEGER) {
            return items.get(position(l, items.size(), "GROUP BY")).expr();
        }
        if (g instanceof Ast.Column c && c.table() == null && !hasColumn(c.name())) {
            for (Ast.SelectItem item : items) {
                if (c.name().equalsIgnoreCase(item.alias())) {
                    return item.expr();
                }
            }
        }
        return g;
    }

    private boolean hasColumn(String name) {
        return sources.stream().anyMatch(s -> s.schema().names().stream().anyMatch(name::equalsIgnoreCase));
    }

    private static int position(Ast.Literal l, int size, String where) {
        long k = (Long) l.value();
        if (k < 1 || k > size) {
            throw SqlException.at(l.pos(), where + " position " + k + " is not in the select list");
        }
        return (int) k - 1;
    }

    /** Projects the select list, then DISTINCT, ORDER BY and LIMIT. */
    private Plan finish(Plan input, Ast.Select select, List<Ast.SelectItem> items, ExprTranslator.Rewrite scope) {
        Schema schema = input.schema();
        clause = "SELECT";
        List<Expr> exprs = new ArrayList<>();
        List<String> display = new ArrayList<>();
        for (Ast.SelectItem item : items) {
            exprs.add(translate(item.expr(), schema, scope));
            display.add(outputName(item, display.size()));
        }
        int visible = exprs.size();
        clause = "ORDER BY";
        List<SortKey> keys = new ArrayList<>();
        for (Ast.OrderItem o : select.orderBy()) {
            int index = orderTarget(o.expr(), items);
            if (index < 0) {
                index = exprs.indexOf(translate(o.expr(), schema, scope));
            }
            if (index < 0) {
                if (select.distinct()) {
                    throw SqlException.at(o.expr().pos(), "with SELECT DISTINCT, ORDER BY must use the select list");
                }
                exprs.add(translate(o.expr(), schema, scope));
                index = exprs.size() - 1;
            }
            keys.add(new SortKey("#" + index, o.descending(), Boolean.TRUE.equals(o.nullsFirst())));
        }
        List<String> internal = new ArrayList<>();
        for (int i = 0; i < exprs.size(); i++) {
            internal.add("#" + i);
        }
        Plan plan = input.project(internal, exprs);
        if (select.distinct()) {
            plan = plan.aggregate(internal.subList(0, visible), List.of(Aggregate.countStar("#count")));
        }
        if (!keys.isEmpty()) {
            plan = plan.sort(keys);
        }
        if (select.limit() != null) {
            plan = plan.limit(select.limit());
        }
        return plan.project(display, internal.subList(0, visible).stream().<Expr>map(Expr::col).toList());
    }

    /** ORDER BY may use a select item's position or alias. */
    private static int orderTarget(Node o, List<Ast.SelectItem> items) {
        if (o instanceof Ast.Literal l && l.kind() == Ast.LiteralKind.INTEGER) {
            return position(l, items.size(), "ORDER BY");
        }
        if (o instanceof Ast.Column c && c.table() == null) {
            for (int i = 0; i < items.size(); i++) {
                if (c.name().equalsIgnoreCase(items.get(i).alias())) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static String outputName(Ast.SelectItem item, int index) {
        if (item.alias() != null) {
            return item.alias();
        }
        return switch (item.expr()) {
            case Ast.Column c -> c.name();
            case Ast.Call c when c.args().size() == 1 && c.args().get(0) instanceof Ast.Star -> "count_star()";
            case Ast.Call c when c.args().size() == 1 && c.args().get(0) instanceof Ast.Column col ->
                    c.name().toLowerCase(Locale.ROOT) + "(" + col.name() + ")";
            default -> "col" + (index + 1);
        };
    }
}
