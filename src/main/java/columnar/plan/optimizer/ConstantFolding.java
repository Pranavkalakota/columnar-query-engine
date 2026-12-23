package columnar.plan.optimizer;

import columnar.exec.agg.Aggregate;
import columnar.exec.row.ObjectRow;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.expr.RowEvaluator;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import columnar.types.DataType;
import columnar.types.Decimals;
import columnar.types.Schema;
import java.util.List;

/** Evaluates constant expressions once, before any row is read. */
public final class ConstantFolding implements Rule {

    private static final Schema NO_COLUMNS = Schema.of();

    @Override
    public String name() {
        return "fold";
    }

    @Override
    public Plan apply(Plan plan) {
        Plan in = Plans.map(plan, this::apply);
        return switch (in) {
            case Plan.Filter f -> filter(f.input(), fold(f.predicate()));
            case Plan.Project p -> new Plan.Project(p.input(), p.names(),
                    p.expressions().stream().map(ConstantFolding::fold).toList());
            case Plan.Aggregation a -> new Plan.Aggregation(a.input(), a.keys(), a.aggregates().stream()
                    .map(x -> x.input() == null ? x : new Aggregate(x.function(), fold(x.input()), x.name()))
                    .toList());
            default -> in;
        };
    }

    /** A TRUE filter goes away; FALSE or NULL reads nothing. */
    private static Plan filter(Plan input, Expr predicate) {
        if (predicate instanceof Expr.Literal l) {
            return Boolean.TRUE.equals(l.value()) ? input : empty(input.schema());
        }
        return new Plan.Filter(input, predicate);
    }

    /** No rows, with the schema the subtree would have had. */
    static Plan empty(Schema schema) {
        return new Plan.Scan(InMemoryTable.of(schema, List.of()), List.of());
    }

    static Expr fold(Expr e) {
        Expr out = switch (e) {
            case Expr.ColumnRef c -> c;
            case Expr.Literal l -> l;
            case Expr.Unary u -> new Expr.Unary(u.op(), fold(u.input()));
            case Expr.Binary b -> binary(b.op(), fold(b.left()), fold(b.right()));
            case Expr.Case c -> new Expr.Case(c.whens().stream().map(w -> Expr.when(
                    fold(w.condition()), fold(w.value()))).toList(),
                    c.otherwise() == null ? null : fold(c.otherwise()));
            case Expr.In in -> new Expr.In(fold(in.input()), in.values());
            case Expr.Like like -> new Expr.Like(fold(like.input()), like.pattern());
        };
        return out instanceof Expr.Literal || !Exprs.columns(out).isEmpty() ? out : evaluate(out);
    }

    /** x AND FALSE is FALSE even when x is NULL. */
    private static Expr binary(BinaryOp op, Expr l, Expr r) {
        if (op.isLogical()) {
            boolean and = op == BinaryOp.AND;
            if (is(l, !and) || is(r, !and)) {
                return Expr.lit(!and);
            }
            if (is(l, and)) {
                return r;
            }
            if (is(r, and)) {
                return l;
            }
        }
        return new Expr.Binary(op, l, r);
    }

    private static boolean is(Expr e, boolean value) {
        return e instanceof Expr.Literal l && Boolean.valueOf(value).equals(l.value());
    }

    /** Anything that throws stays, failing only if a row arrives. */
    private static Expr evaluate(Expr e) {
        try {
            DataType type = e.type(NO_COLUMNS);
            Object value = new RowEvaluator(e, NO_COLUMNS).evaluate(new ObjectRow(NO_COLUMNS));
            return new Expr.Literal(value == null ? null : normalized(value, type, e), type);
        } catch (RuntimeException ex) {
            return e;
        }
    }

    private static Object normalized(Object value, DataType type, Expr e) {
        return switch (type) {
            case DECIMAL -> Decimals.toBigDecimal((Long) value, e.scale(NO_COLUMNS));
            case INT32, DATE -> ((Number) value).intValue();
            case INT64 -> ((Number) value).longValue();
            case DOUBLE -> ((Number) value).doubleValue();
            default -> value;
        };
    }
}
