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

    public static final String Q12_SQL = """
            SELECT l_shipmode,
                   sum(CASE WHEN o_orderpriority = '1-URGENT' OR o_orderpriority = '2-HIGH'
                            THEN 1 ELSE 0 END) AS high_line_count,
                   sum(CASE WHEN o_orderpriority <> '1-URGENT' AND o_orderpriority <> '2-HIGH'
                            THEN 1 ELSE 0 END) AS low_line_count
            FROM orders, lineitem
            WHERE o_orderkey = l_orderkey AND l_shipmode IN ('MAIL', 'SHIP')
              AND l_commitdate < l_receiptdate AND l_shipdate < l_commitdate
              AND l_receiptdate >= DATE '1994-01-01' AND l_receiptdate < DATE '1995-01-01'
            GROUP BY l_shipmode
            ORDER BY l_shipmode
            """;

    public static final String Q14_SQL = """
            SELECT 100.00 * sum(CASE WHEN p_type LIKE 'PROMO%'
                                     THEN l_extendedprice * (1 - l_discount) ELSE 0 END)
                   / sum(l_extendedprice * (1 - l_discount)) AS promo_revenue
            FROM lineitem, part
            WHERE l_partkey = p_partkey
              AND l_shipdate >= DATE '1995-09-01' AND l_shipdate < DATE '1995-10-01'
            """;

    /** Q13's inner query; the outer one needs a derived table. */
    public static final String Q13_COUNTS_SQL = """
            SELECT c_custkey, count(o_orderkey) AS c_count
            FROM customer LEFT JOIN orders
              ON c_custkey = o_custkey AND o_comment NOT LIKE '%special%requests%'
            GROUP BY c_custkey
            """;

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

    /** The first CASE's OR is written as IN; same result. */
    public static Plan q12(InMemoryTable orders, InMemoryTable lineitem) {
        Expr shipped = col("l_receiptdate").binary(BinaryOp.GREATER_OR_EQUAL, Expr.date("1994-01-01"))
                .binary(BinaryOp.AND, col("l_receiptdate").binary(BinaryOp.LESS, Expr.date("1995-01-01")))
                .binary(BinaryOp.AND, col("l_shipmode").in(Expr.lit("MAIL"), Expr.lit("SHIP")))
                .binary(BinaryOp.AND, col("l_commitdate").binary(BinaryOp.LESS, col("l_receiptdate")))
                .binary(BinaryOp.AND, col("l_shipdate").binary(BinaryOp.LESS, col("l_commitdate")));
        Plan items = Plan.scan(lineitem, "l_orderkey", "l_shipmode", "l_shipdate", "l_commitdate", "l_receiptdate")
                .filter(shipped);
        Expr high = col("o_orderpriority").in(Expr.lit("1-URGENT"), Expr.lit("2-HIGH"));
        Expr low = col("o_orderpriority").binary(BinaryOp.NOT_EQUAL, Expr.lit("1-URGENT"))
                .binary(BinaryOp.AND, col("o_orderpriority").binary(BinaryOp.NOT_EQUAL, Expr.lit("2-HIGH")));
        return Plan.scan(orders, "o_orderkey", "o_orderpriority")
                .join(items, List.of("o_orderkey"), List.of("l_orderkey"))
                .aggregate(List.of("l_shipmode"), List.of(
                        Aggregate.sum(countIf(high), "high_line_count"),
                        Aggregate.sum(countIf(low), "low_line_count")))
                .sort(SortKey.asc("l_shipmode"));
    }

    public static Plan q14(InMemoryTable lineitem, InMemoryTable part) {
        Plan items = Plan.scan(lineitem, "l_partkey", "l_extendedprice", "l_discount", "l_shipdate")
                .filter(col("l_shipdate").binary(BinaryOp.GREATER_OR_EQUAL, Expr.date("1995-09-01"))
                        .binary(BinaryOp.AND, col("l_shipdate").binary(BinaryOp.LESS, Expr.date("1995-10-01"))));
        Expr promo = Expr.cases(List.of(Expr.when(col("p_type").like("PROMO%"), discounted())), Expr.lit(0L));
        return Plan.scan(part, "p_partkey", "p_type")
                .join(items, List.of("p_partkey"), List.of("l_partkey"))
                .aggregate(List.of(), List.of(Aggregate.sum(promo, "promo"), Aggregate.sum(discounted(), "total")))
                .project(List.of("promo_revenue"), List.of(Expr.lit(100.0)
                        .binary(BinaryOp.MULTIPLY, col("promo")).binary(BinaryOp.DIVIDE, col("total"))));
    }

    public static Plan q13Counts(InMemoryTable customer, InMemoryTable orders) {
        Plan kept = Plan.scan(orders, "o_orderkey", "o_custkey", "o_comment")
                .filter(Expr.not(col("o_comment").like("%special%requests%")));
        return Plan.scan(customer, "c_custkey")
                .leftJoin(kept, List.of("c_custkey"), List.of("o_custkey"))
                .aggregate(List.of("c_custkey"), List.of(Aggregate.count(col("o_orderkey"), "c_count")));
    }

    private static Expr countIf(Expr condition) {
        return Expr.cases(List.of(Expr.when(condition, Expr.lit(1L))), Expr.lit(0L));
    }
}
