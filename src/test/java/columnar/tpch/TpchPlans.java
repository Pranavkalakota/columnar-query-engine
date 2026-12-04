package columnar.tpch;

import columnar.exec.agg.Aggregate;
import columnar.exec.sort.SortKey;
import columnar.expr.BinaryOp;
import columnar.expr.Expr;
import columnar.plan.Plan;
import columnar.storage.InMemoryTable;
import java.util.List;

/** TPC-H queries written once, as logical plans. */
public final class TpchPlans {

    private TpchPlans() {
    }

    public static final String Q6_SQL = """
            SELECT sum(l_extendedprice * l_discount) AS revenue
            FROM lineitem
            WHERE l_shipdate >= DATE '1994-01-01' AND l_shipdate < DATE '1995-01-01'
              AND l_discount >= 0.05 AND l_discount <= 0.07 AND l_quantity < 24
            """;

    public static final String Q1_SQL = """
            SELECT l_returnflag, l_linestatus,
                   sum(l_quantity) AS sum_qty, sum(l_extendedprice) AS sum_base_price,
                   sum(l_extendedprice * (1 - l_discount)) AS sum_disc_price,
                   sum(l_extendedprice * (1 - l_discount) * (1 + l_tax)) AS sum_charge,
                   avg(l_quantity) AS avg_qty, avg(l_extendedprice) AS avg_price,
                   avg(l_discount) AS avg_disc, count(*) AS count_order
            FROM lineitem
            WHERE l_shipdate <= DATE '1998-09-02'
            GROUP BY l_returnflag, l_linestatus
            ORDER BY l_returnflag, l_linestatus
            """;

    /** Q3 with revenue moved last, where grouping puts it. */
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

    private static Expr col(String name) {
        return Expr.col(name);
    }

    private static Expr discounted() {
        return col("l_extendedprice").binary(BinaryOp.MULTIPLY,
                Expr.lit(1.0).binary(BinaryOp.SUBTRACT, col("l_discount")));
    }

    /** Scans four columns, as the PRD's own example does. */
    public static Plan q6(InMemoryTable lineitem) {
        Expr predicate = col("l_shipdate").binary(BinaryOp.GREATER_OR_EQUAL, Expr.date("1994-01-01"))
                .binary(BinaryOp.AND, col("l_shipdate").binary(BinaryOp.LESS, Expr.date("1995-01-01")))
                .binary(BinaryOp.AND, col("l_discount").binary(BinaryOp.GREATER_OR_EQUAL, Expr.lit(0.05)))
                .binary(BinaryOp.AND, col("l_discount").binary(BinaryOp.LESS_OR_EQUAL, Expr.lit(0.07)))
                .binary(BinaryOp.AND, col("l_quantity").binary(BinaryOp.LESS, Expr.lit(24.0)));
        return Plan.scan(lineitem, "l_shipdate", "l_discount", "l_quantity", "l_extendedprice")
                .filter(predicate)
                .aggregate(List.of(), List.of(Aggregate.sum(
                        col("l_extendedprice").binary(BinaryOp.MULTIPLY, col("l_discount")), "revenue")));
    }

    public static Plan q1(InMemoryTable lineitem) {
        Expr charge = discounted().binary(BinaryOp.MULTIPLY, Expr.lit(1.0).binary(BinaryOp.ADD, col("l_tax")));
        return Plan.scan(lineitem)
                .filter(col("l_shipdate").binary(BinaryOp.LESS_OR_EQUAL, Expr.date("1998-09-02")))
                .aggregate(List.of("l_returnflag", "l_linestatus"), List.of(
                        Aggregate.sum(col("l_quantity"), "sum_qty"),
                        Aggregate.sum(col("l_extendedprice"), "sum_base_price"),
                        Aggregate.sum(discounted(), "sum_disc_price"),
                        Aggregate.sum(charge, "sum_charge"),
                        Aggregate.avg(col("l_quantity"), "avg_qty"),
                        Aggregate.avg(col("l_extendedprice"), "avg_price"),
                        Aggregate.avg(col("l_discount"), "avg_disc"),
                        Aggregate.countStar("count_order")))
                .sort(SortKey.asc("l_returnflag"), SortKey.asc("l_linestatus"));
    }

    public static Plan q3(InMemoryTable customer, InMemoryTable orders, InMemoryTable lineitem) {
        return q3Grouped(customer, orders, lineitem)
                .sort(SortKey.desc("revenue"), SortKey.asc("o_orderdate"))
                .limit(10);
    }

    /** Builds each join's smaller side, chosen by hand. */
    public static Plan q3Grouped(InMemoryTable customer, InMemoryTable orders, InMemoryTable lineitem) {
        Plan customers = Plan.scan(customer)
                .filter(col("c_mktsegment").binary(BinaryOp.EQUAL, Expr.lit("BUILDING")));
        Plan early = Plan.scan(orders)
                .filter(col("o_orderdate").binary(BinaryOp.LESS, Expr.date("1995-03-15")));
        Plan late = Plan.scan(lineitem)
                .filter(col("l_shipdate").binary(BinaryOp.GREATER, Expr.date("1995-03-15")));
        return late.join(early.join(customers, List.of("o_custkey"), List.of("c_custkey")),
                        List.of("l_orderkey"), List.of("o_orderkey"))
                .aggregate(List.of("l_orderkey", "o_orderdate", "o_shippriority"),
                        List.of(Aggregate.sum(discounted(), "revenue")));
    }
}
