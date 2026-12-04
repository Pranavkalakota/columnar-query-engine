package columnar.tpch;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import java.util.List;

public final class TpchQueries {

    private TpchQueries() {
    }

    public static final String Q1_SQL = """
            SELECT l_returnflag, l_linestatus,
                   sum(l_quantity) AS sum_qty,
                   sum(l_extendedprice) AS sum_base_price,
                   sum(l_extendedprice * (1 - l_discount)) AS sum_disc_price,
                   sum(l_extendedprice * (1 - l_discount) * (1 + l_tax)) AS sum_charge,
                   avg(l_quantity) AS avg_qty,
                   avg(l_extendedprice) AS avg_price,
                   avg(l_discount) AS avg_disc,
                   count(*) AS count_order
            FROM lineitem
            WHERE l_shipdate <= DATE '1998-12-01' - INTERVAL '90' day
            GROUP BY l_returnflag, l_linestatus
            ORDER BY l_returnflag, l_linestatus
            """;

    public static final String Q3_GROUPED_SQL = """
            SELECT l_orderkey, o_orderdate, o_shippriority,
                   sum(l_extendedprice * (1 - l_discount)) AS revenue
            FROM customer, orders, lineitem
            WHERE c_mktsegment = 'BUILDING'
              AND c_custkey = o_custkey AND l_orderkey = o_orderkey
              AND o_orderdate < DATE '1995-03-15' AND l_shipdate > DATE '1995-03-15'
            GROUP BY l_orderkey, o_orderdate, o_shippriority
            """;

    public static final String Q3_SQL = Q3_GROUPED_SQL + "ORDER BY revenue DESC, o_orderdate\nLIMIT 10\n";

    public static final String Q6_SQL = """
            SELECT SUM(l_extendedprice * l_discount) AS revenue
            FROM lineitem
            WHERE l_shipdate >= DATE '1994-01-01' AND l_shipdate < DATE '1995-01-01'
              AND l_discount >= 0.05 AND l_discount <= 0.07 AND l_quantity < 24
            """;

    public static Plan q1(InMemoryTable lineitem) {
        return Plan.scan(lineitem)
                .filter(Expr.col("l_shipdate").binary(BinaryOp.LESS_OR_EQUAL, Expr.date("1998-09-02")))
                .aggregate(List.of("l_returnflag", "l_linestatus"), q1Aggregates())
                .sort(SortKey.asc("l_returnflag"), SortKey.asc("l_linestatus"));
    }

    public static Plan q3Grouped(InMemoryTable customer, InMemoryTable orders, InMemoryTable lineitem) {
        Plan customers = Plan.scan(customer)
                .filter(Expr.col("c_mktsegment").binary(BinaryOp.EQUAL, Expr.lit("BUILDING")));
        Plan withCustomer = Plan.scan(orders)
                .filter(Expr.col("o_orderdate").binary(BinaryOp.LESS, Expr.date("1995-03-15")))
                .join(customers, "o_custkey", "c_custkey");
        return Plan.scan(lineitem)
                .filter(Expr.col("l_shipdate").binary(BinaryOp.GREATER, Expr.date("1995-03-15")))
                .join(withCustomer, "l_orderkey", "o_orderkey")
                .aggregate(List.of("l_orderkey", "o_orderdate", "o_shippriority"),
                        List.of(Aggregate.sum(discounted(), "revenue")));
    }

    public static Plan q3(InMemoryTable customer, InMemoryTable orders, InMemoryTable lineitem) {
        return q3Grouped(customer, orders, lineitem)
                .sort(SortKey.desc("revenue"), SortKey.asc("o_orderdate"))
                .limit(10);
    }

    public static Plan q6(InMemoryTable lineitem) {
        return Plan.scan(lineitem)
                .filter(q6Predicate())
                .aggregate(List.of(), List.of(Aggregate.sum(
                        Expr.col("l_extendedprice").binary(BinaryOp.MULTIPLY, Expr.col("l_discount")), "revenue")));
    }

    public static Expr q6Predicate() {
        return and(and(and(
                Expr.col("l_shipdate").binary(BinaryOp.GREATER_OR_EQUAL, Expr.date("1994-01-01")),
                Expr.col("l_shipdate").binary(BinaryOp.LESS, Expr.date("1995-01-01"))),
                and(Expr.col("l_discount").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(0.05)),
                        Expr.col("l_discount").binary(BinaryOp.LESS_OR_EQUAL, Expr.lit(0.07)))),
                Expr.col("l_quantity").binary(BinaryOp.LESS, Expr.lit(24.0)));
    }

    private static Expr and(Expr left, Expr right) {
        return left.binary(BinaryOp.AND, right);
    }

    private static Expr discounted() {
        return Expr.col("l_extendedprice").binary(BinaryOp.MULTIPLY,
                Expr.lit(1.0).binary(BinaryOp.SUBTRACT, Expr.col("l_discount")));
    }

    private static List<Aggregate> q1Aggregates() {
        Expr charge = discounted().binary(BinaryOp.MULTIPLY,
                Expr.lit(1.0).binary(BinaryOp.ADD, Expr.col("l_tax")));
        return List.of(
                Aggregate.sum(Expr.col("l_quantity"), "sum_qty"),
                Aggregate.sum(Expr.col("l_extendedprice"), "sum_base_price"),
                Aggregate.sum(discounted(), "sum_disc_price"),
                Aggregate.sum(charge, "sum_charge"),
                Aggregate.avg(Expr.col("l_quantity"), "avg_qty"),
                Aggregate.avg(Expr.col("l_extendedprice"), "avg_price"),
                Aggregate.avg(Expr.col("l_discount"), "avg_disc"),
                Aggregate.countStar("count_order"));
    }
}
