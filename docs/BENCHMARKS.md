# Benchmarks

Every number here comes from a run of `columnar.bench.Q6Benchmark` on the
hardware named below. Nothing is estimated, and nothing is quoted without the
method that produced it.

## Method

- The table is loaded into memory **once, before timing starts**.
- 8 warmup runs, discarded, so HotSpot has compiled the hot paths.
- 15 measured runs; the median is reported, with min and max.
- The benchmark refuses to print a result if any two engines disagree.
- Fixed heap (`-Xms4g -Xmx4g -XX:+AlwaysPreTouch`) to keep GC out.
- Each engine settles the heap before its warmups, for the reason below.

Reproduce with:

```
./benchmarks/scripts/gen_tpch.sh 0.1
mvn -q test-compile
java -Xms4g -Xmx4g -XX:+AlwaysPreTouch \
  -cp target/classes:target/test-classes \
  columnar.bench.Q6Benchmark data/sf0.1 8 15
# or columnar.bench.Q1Benchmark data/sf0.1 10 21
# or columnar.bench.SortBenchmark data/sf0.1 5 11, plus a limit for TopN
# or columnar.bench.Q3Benchmark data/sf0.1 8 15
# or columnar.bench.Q12Q14Benchmark data/sf0.1 Q12 8 15 (or Q14)
# or columnar.bench.OptimizerBenchmark data/sf1 5 9, with -Xms12g -Xmx12g
# or columnar.bench.ParquetBenchmark data/sf1/lineitem.parquet 5 9, with -Xms8g -Xmx8g
# or columnar.bench.ScalingBenchmark data/sf1 parquet 5 9, with -Xms8g -Xmx8g (memory: 12g)
#    and the test classpath from mvn dependency:build-classpath, for DuckDB
```

## The harness settles between engines, and it mattered

Engines are timed one after another in the same JVM. Until 2026-11-18 nothing
cleared the heap between them, and on Q1 that made the numbers meaningless: the
row engines allocate a boxed key per row, so by the time the vectorized engine
was timed it had inherited the garbage of roughly eighteen million objects.

Eleven runs of Q1 under the old harness gave speedups from **1.6x to 4.8x**,
with `ROW_TUNED` itself swinging between 86 ms and 166 ms. The spread was in
the measurement, not the engines. Adding a `System.gc()` and a short pause
before each engine's warmups collapsed it: six runs then gave 2.92x to 3.19x,
with `ROW_TUNED` varying by 1.4%.

**Every number below was measured with the settle in place.** The Q6 figures
are therefore lower than the ones published on 2026-11-02, which claimed 14.7x
over `ROW_TUNED`. That earlier figure was measured without it, and the
vectorized engine, timed last, benefited from a heap the row engines had
already warmed. The honest figure is the one here. A number that moves when
the harness is fixed was never the engine's number.

## Benchmarks run through the plan builder

Since 2026-12-04 every benchmark builds its query once as a logical plan and
runs it through the `Engine`, rather than wiring operators by hand per
engine. Q6's plan scans four named columns, so it now also passes through a
column pick on every engine.

Re-measured after the change, every quoted ratio held: Q6 12.41x and 13.63x,
Q1 3.10x and 3.14x, Q3 2.63x and 2.73x, the sort 1.61x, each at or above the
figure quoted below. Q6's revenue and the sort's order checksum came out bit
for bit the same as before. Absolute times ran about 5% slower on every
engine alike, which points at the machine on that day rather than at the
plan path, so the tables below keep their original measurements.

## TPC-H Q6, scale factor 0.1

600,572 lineitem rows held in memory, single thread, hot cache.
Apple M4 Pro, 12 cores, 24 GB; OpenJDK 21.0.12.1.
8 warmups discarded, 15 measured runs, all three engines in one process.

| Engine | median | min | max |
|---|---:|---:|---:|
| `ROW_BOXED` | 98.34 ms | 96.53 | 135.43 |
| `ROW_TUNED` | 25.71 ms | 25.03 | 26.62 |
| `VECTOR` | 2.08 ms | 1.79 | 2.21 |

**`VECTOR` is 12.4x faster than `ROW_TUNED`, and 47.4x faster than
`ROW_BOXED`.** Four settled runs gave 12.38x, 12.42x, 12.84x and 12.98x; the
lowest is the one to quote.

All three engines return exactly 11,803,420.2534 — the same `double`, bit for
bit, because the vectorized sum folds in the same order the row engine does.
The benchmark refuses to print a result when they disagree, and `TpchQ6Test`
checks the same query against DuckDB.

## TPC-H Q6, scale factor 1

6,001,215 lineitem rows, same machine and harness, run with the PRD's flags
(`-Xms8g -Xmx8g -XX:+AlwaysPreTouch -XX:+UseParallelGC`) on 2026-12-05.
The run with the lowest ratio of four:

| Engine | median | min | max |
|---|---:|---:|---:|
| `ROW_BOXED` | 973.89 ms | 938.01 | 1247.18 |
| `ROW_TUNED` | 274.90 ms | 271.80 | 279.28 |
| `VECTOR` | 24.23 ms | 22.83 | 29.00 |

**`VECTOR` is 11.3x faster than `ROW_TUNED` at SF1, and 40.2x faster than
`ROW_BOXED`.** Four runs gave 11.34x, 11.94x, 12.43x and 12.60x. Two SF0.1
runs with the same flags gave 12.22x and 13.76x, so the speedup holds at ten
times the data, a little lower. All engines return 123,141,078.228 and
`TpchScaleCheck` matches it against DuckDB.

`ROW_TUNED` took 10.2x as long for 10x the rows, `VECTOR` about 11x. A likely
reason: the first filter reads all of `l_shipdate`, 24 MB at SF1 against
2.4 MB at SF0.1, so less of it stays in cache between runs. That is a guess
from the numbers, not a profile.

## TPC-H Q1, scale factor 0.1

Q1 exactly as the specification writes it: every column, including
`sum(l_extendedprice * (1 - l_discount) * (1 + l_tax))`, grouped on
`l_returnflag` and `l_linestatus`, with its `ORDER BY`. 10 warmups, 21
measured runs.

| Engine | median | min | max |
|---|---:|---:|---:|
| `ROW_BOXED` | 148.20 ms | 146.31 | 166.47 |
| `ROW_TUNED` | 87.57 ms | 87.12 | 89.66 |
| `VECTOR` | 29.35 ms | 28.61 | 29.68 |

**`VECTOR` is 2.9x faster than `ROW_TUNED`, and 5.0x faster than `ROW_BOXED`.**
Four runs of the full query gave 2.96x to 3.10x; seven earlier runs without
the final sort gave 2.92x to 3.19x. The sort adds nothing measurable, since
Q1 produces four rows. 2.92x is the lowest of all eleven, so 2.9x is the
figure to quote. All three engines produce identical output, in order.

## TPC-H Q3, scale factor 0.1

Two hash joins: 3,111 `BUILDING` customers are built and probed by 72,678
early orders, giving 15,224 rows; those are built and probed by 324,322 late
line items, of which 3,321 match. Then a `GROUP BY` into 1,216 groups, an
`ORDER BY` on revenue, and `LIMIT 10`. Revenue is moved to the end of the
select list, where grouping puts it; otherwise this is Q3 as written.
8 warmups, 15 measured runs.

| Engine | median | min | max |
|---|---:|---:|---:|
| `ROW_BOXED` | 120.04 ms | 117.50 | 134.29 |
| `ROW_TUNED` | 29.91 ms | 29.10 | 30.92 |
| `VECTOR` | 11.49 ms | 11.03 | 11.90 |

**`VECTOR` is 2.6x faster than `ROW_TUNED`, and about 10x faster than
`ROW_BOXED`.** Three runs gave 2.60x, 2.68x and 2.76x. All three engines return
the same ten rows, and `TpchQ3Test` checks them, and every group behind the
limit, against DuckDB.

**The first measurement said 6.5x, and was wrong.** The row join copied all
sixteen columns of every probe row, boxed, before checking its key, so it paid
to copy 324,322 line items in order to use 3,321 of them. A row-at-a-time join
has no reason to do that. Once it read the key first and copied only on a
match, `ROW_TUNED` fell from about 76 ms to about 30 ms and the speedup fell
with it. Same lesson as the harness bug: a baseline that loses through
carelessness turns the speedup into a measurement of the carelessness.

**Why 2.6x and not more.** Q3's cost is the lineitem probe: 324,322 rows each
need a hash lookup, in both engines, and batching cannot vectorize a hash
probe. It sits with Q1, which is dominated by hashing in the same way, rather
than with Q6, which is not.

## Why Q1 gains 2.9x where Q6 gains 12.4x

This is the most useful number in the file, because it shows where
vectorization stops helping.

**Selectivity.** Q6 keeps 11,618 of 600,572 rows, 1.9%. Q1 keeps 591,856, or
98.5% — both measured, not estimated. Q6's kernel chain throws away almost
everything on the first comparison, so the aggregate runs over a short
selection vector. Q1's filter does nothing useful, and every surviving row
reaches the aggregate.

**Grouping is per-row in both engines.** Each of Q1's 591,856 surviving rows
needs its group looked up in a hash table. Batching does not remove that probe;
it only makes the work around it cheaper. The vectorized engine still wins,
because the key compare reads bytes instead of boxed objects and the aggregates
fold over primitive arrays, but it cannot vectorize the probe itself.

**Q1 does more real arithmetic.** Eight aggregates, two of them over
multi-operand expressions, are work both engines must do.

So 12.4x is what vectorization buys on a selective scan-and-aggregate, and 2.9x
is what it buys when the filter passes nearly everything and the query is
dominated by hashing. Quoting the first figure alone would describe the
friendlier half of the engine.

## TPC-H Q12 and Q14, scale factor 0.1

Both run as TPC-H writes them, except that Q12's `x = a OR x = b` is planned
as `x IN (a, b)`, which is equal under three-valued logic. 8 warmups, 15
measured runs, three rounds each on 2026-12-11. The round with the lowest
ratio:

| Query | `ROW_BOXED` | `ROW_TUNED` | `VECTOR` |
|---|---:|---:|---:|
| Q12 | 145.57 ms | 32.45 ms | 4.41 ms |
| Q14 | 100.75 ms | 16.32 ms | 2.09 ms |

**`VECTOR` is 7.4x faster than `ROW_TUNED` on Q12 and 7.8x on Q14.** Rounds
gave 7.36x to 7.41x on Q12 and 7.82x to 8.53x on Q14. All engines return the
same rows: 647 and 945 `MAIL` lines, 620 and 943 `SHIP` lines, and a promo
share of 16.28%.

**Why they land between Q3 and Q6.** Both filter `lineitem` hard before the
join. Q14 keeps one month of ship dates, 1.3% of rows; Q12 keeps a year of receipt
dates, two ship modes and two date orderings, 0.5% of rows. The kernels discard
those rows a batch at a time, as in Q6, and the join that follows is small.
Q3's lineitem filter keeps over half the rows, so its time goes to hashing.

## A full sort of lineitem, scale factor 0.1

All 600,572 rows and all 16 columns, ordered by `l_shipdate`,
`l_extendedprice DESC`, then the primary key so the order is total. This is
not a TPC-H query; it exists to measure the sort operator on a large input.
5 warmups, 11 measured runs. The engines are checked to agree by an
order-sensitive checksum over every output row.

| Engine | median | min | max |
|---|---:|---:|---:|
| `ROW_BOXED` | 452.74 ms | 411.58 | 481.25 |
| `ROW_TUNED` | 384.29 ms | 376.56 | 499.89 |
| `VECTOR` | 232.49 ms | 229.34 | 238.39 |

**`VECTOR` is 1.6x faster than `ROW_TUNED`, and 1.9x faster than
`ROW_BOXED`.** Three runs gave 1.60x, 1.64x and 1.65x.

**The first version managed 1.12x**, and the reason is worth recording.
Timing its three phases separately showed the copy-in at about 44 ms, the
sort at about 122 ms, and the gather — writing the sorted rows back out — at
about 180 ms, more than the sort itself. The gather was making one virtual
call per value: 16 columns times 600,572 rows is 9.6 million calls, each
re-checking bounds. That is row-at-a-time code inside the vectorized engine.
Replacing it with one bulk gather per column per batch, writing straight into
the primitive array, took the gather to about 69 ms. Output did not change;
the checksum is identical before and after.

**Why a sort gains far less than a filter.** A sort's work is mostly moving
data and comparing it, and both engines do the same O(n log n) comparisons.
Every one of the 600,572 rows survives, so there is no selectivity to exploit,
and five of the sixteen columns are strings that must be copied twice.

**What is left on the table.** The comparison phase, about 122 ms, is now the
largest. Each comparison calls through the column buffers, and with keys of
three different types that call cannot be inlined. The known fix is to
encode the sort keys into fixed-width normalized keys and compare those as
plain integers or bytes, which is what DuckDB does. It has not been done here.

## TopN: the same sort with LIMIT 10, scale factor 0.1

The query from the previous section with `LIMIT 10` added, which the planner
runs as TopN. Same flags, 5 warmups, 11 measured runs, run on 2026-12-10
alternating with the full sort. The round with the lowest ratio:

| Engine | median | min | max |
|---|---:|---:|---:|
| `ROW_BOXED` | 98.50 ms | 77.78 | 131.36 |
| `ROW_TUNED` | 5.78 ms | 5.29 | 5.84 |
| `VECTOR` | 0.95 ms | 0.88 | 1.46 |

**`VECTOR` is 6.1x faster than `ROW_TUNED`.** Three rounds gave 6.08x, 6.34x
and 6.60x. Against the vector engine's own full sort in the same rounds,
244.24 to 270.89 ms, TopN is **265x to 291x faster**. The prediction was 20x.

**Why so much more than predicted.** The full sort copies all 16 columns of
600,572 rows and makes about 11 million comparisons. TopN reads one column.
Once the heap holds ten early ship dates, almost no row beats the worst of
them, so each batch costs one comparison loop over `l_shipdate` and nothing is
copied. That is about 1.5 ns per row.

**Why the boxed engine barely gains.** `ROW_BOXED` boxes all 16 columns of
every row before TopN sees it, and that scan cost is most of its 98 ms. The
tuned engine reads only the key through a primitive getter, so a losing row
costs it about 10 ns.

This is the friendliest case for TopN: a small limit and a first key with
many distinct values. With a limit near the row count, TopN does the work of a
full sort.

## Scale check at SF1: correctness and memory, not speed

`columnar.tpch.TpchScaleCheck` loads `customer`, `orders`, `lineitem` and
`part`, runs Q1, Q3, every group behind Q3's limit, Q6, Q12 and Q14 on all three
engines, and compares each result with DuckDB. Run with the PRD's settings
(`-Xms8g -Xmx8g -XX:+AlwaysPreTouch -XX:+UseParallelGC`) on 2026-12-10:

| | SF0.1 | SF1 |
|---|---:|---:|
| lineitem rows | 600,572 | 6,001,215 |
| four tables loaded | 0.3 s | 2.3 s |
| heap they occupy | 143 MB | 1,429 MB |
| vector Q6, bytes allocated per row | 0.120 | 0.104 |
| `ROW_TUNED` Q6, bytes allocated per row | 35.8 | 35.6 |

Every query matched DuckDB on every engine at both scale factors. The vector
path allocates a tenth of a byte per row, far below the sixteen bytes even
the smallest Java object takes, so nothing is allocated per row; what remains
is per batch. Allocation was counted with the JVM's per-thread allocation
counter around a warm run.

The load itself was profiled with JFR on 2026-12-05. It showed a String, a
`char[]` and a `FloatingDecimal` buffer for every double field: 629 bytes
allocated per `lineitem` row. Parsing decimals straight from the bytes (see
DESIGN.md) cut that to 212 bytes per row, all primitive arrays allocated once
per batch, and the three-table load, before `part` was added, from 2.8 s to
2.0 s with the same flags.
Results did not change: every query above still matches DuckDB.

The timings that program prints are single unwarmed runs and are not quoted
anywhere. The SF1 Q6 speedup above comes from the benchmark harness.

## Columnar file: compression per column, SF1

`columnar.storage.colfile.ColFileStats` writes `lineitem` as a colfile with the
default 131,072-row groups (46 at SF1) and compares each column's stored bytes
with what PLAIN would take. Every one of the 96,019,440 values was then read
back and compared with the loaded table: all identical. Measured 2026-12-05.

| column | type | PLAIN MB | stored MB | ratio | encoding |
|---|---|---:|---:|---:|---|
| l_orderkey | INT64 | 45.8 | 17.2 | 2.7x | RLE |
| l_partkey | INT64 | 45.8 | 45.8 | 1.0x | PLAIN |
| l_suppkey | INT64 | 45.8 | 15.0 | 3.1x | DICTIONARY |
| l_linenumber | INT64 | 45.8 | 5.7 | 8.0x | DICTIONARY |
| l_quantity | DOUBLE | 45.8 | 5.7 | 8.0x | DICTIONARY |
| l_extendedprice | DOUBLE | 45.8 | 45.8 | 1.0x | PLAIN |
| l_discount | DOUBLE | 45.8 | 5.7 | 8.0x | DICTIONARY |
| l_tax | DOUBLE | 45.8 | 5.7 | 8.0x | DICTIONARY |
| l_returnflag | VARCHAR | 28.6 | 5.7 | 5.0x | DICTIONARY |
| l_linestatus | VARCHAR | 28.6 | 5.7 | 5.0x | DICTIONARY |
| l_shipdate | DATE | 22.9 | 11.9 | 1.9x | DICTIONARY |
| l_commitdate | DATE | 22.9 | 11.9 | 1.9x | DICTIONARY |
| l_receiptdate | DATE | 22.9 | 11.9 | 1.9x | DICTIONARY |
| l_shipinstruct | VARCHAR | 91.6 | 5.7 | 16.0x | DICTIONARY |
| l_shipmode | VARCHAR | 47.4 | 5.7 | 8.3x | DICTIONARY |
| l_comment | VARCHAR | 174.5 | 174.5 | 1.0x | PLAIN |
| **all columns** | | **805.7** | **379.7** | **2.1x** | |

The file is 379 MB against 732 MB of `.tbl` text, written in 3.3 s.

- Columns with at most 256 distinct values cost one byte a row, hence the flat 8.0x on 8-byte types.
- Dates have more than 256 distinct values per row group, so codes take two bytes: 1.9x on 4-byte values.
- `l_orderkey` is sorted with about four rows per order, which is where RLE wins.
- `l_partkey` has more distinct values per row group than a dictionary allows at SF1, so it falls back to PLAIN.
- `l_comment` and `l_extendedprice` are nearly unique and stay PLAIN; only a general-purpose codec (LZ4, P2) would shrink them.

### Q6 bytes read from that file

- Q6 names 4 of 16 columns and reads 69.1 of 379.7 MB, 5.5x less. Measured 2026-12-07.
- Zone maps skip 0 of 46 row groups, since `lineitem` is not sorted by ship date.
- This counts bytes read, not time.

## Optimizer rules, scale factor 1

`columnar.bench.OptimizerBenchmark` binds each TPC-H query from its SQL text
and times it on `VECTOR` with all rules on, all off, and each rule off alone.
5 warmups, 9 measured runs, `-Xms12g -Xmx12g`, Apple M4 Pro, measured
2026-12-15. It refuses to print unless every setting returns the same rows.

| Query | all on | all off | `fold` off | `pushdown` off | `buildside` off | `prune` off |
|---|---:|---:|---:|---:|---:|---:|
| Q1 | 315.2 ms | 316.0 | 315.5 | 316.0 | 316.2 | 316.8 |
| Q3 | 77.7 ms | 3,894.4 | 81.6 | 449.9 | 183.7 | 164.1 |
| Q6 | 22.8 ms | 23.3 | 23.2 | 22.8 | 22.8 | 22.5 |
| Q12 | 98.7 ms | 1,649.5 | 94.3 | 438.4 | 94.7 | 110.3 |
| Q14 | 28.6 ms | 1,546.5 | 27.5 | 297.6 | 27.0 | 80.9 |

- Q3 with no rules is 50x slower: every join carries all columns of all rows.
- Pushdown is worth 5.8x on Q3, 4.4x on Q12 and 10.4x on Q14.
- Building from the smaller side is worth 2.4x on Q3: SQL lists customer first, so unswapped it builds the orders.
- Pruning is worth 2.1x on Q3 and 2.8x on Q14, from copying fewer columns through joins.
- Q1 and Q6 read one table with every filter already on it, so no rule changes them.
- Q12's and Q14's `fold` and `buildside` columns run the same plan as all on; the 4-6% is run-to-run spread.

### Pruning, measured in bytes, from the colfile

The same SQL over `lineitem.cqf`, whose scan reads every column unless pruned:

| Query | prune on | prune off |
|---|---:|---:|
| Q6 | 66.6 ms, 72.5 MB | 565.5 ms, 398.1 MB |
| Q1 | 466.1 ms, 90.5 MB | 858.8 ms, 398.1 MB |

- Q6 reads 5.5x fewer bytes and runs 8.5x faster.
- These are warm-cache numbers: the file was read just before, so the OS cache holds it.

## Parquet scan against DuckDB, scale factor 1

`columnar.bench.ParquetBenchmark` reads DuckDB's SF1 `lineitem.parquet`
(6,001,215 rows, 49 row groups, Snappy, 209.9 MB) with this reader and with
DuckDB's, through the same SQL. 5 warmups, 9 measured runs, `-Xms8g -Xmx8g`,
Apple M4 Pro, hot cache, measured 2026-12-17. It refuses to print unless both
return the same rows.

| Workload | this reader | DuckDB, 1 thread | DuckDB, 12 threads | DuckDB 1 thread is |
|---|---:|---:|---:|---:|
| `sum(l_quantity)` | 22.3 ms | 8.6 ms | 3.7 ms | 2.6x faster |
| `min` of all 16 columns | 1,323.5 ms | 425.5 ms | 53.5 ms | 3.1x faster |
| TPC-H Q6 | 108.6 ms | 59.4 ms | 9.3 ms | 1.8x faster |
| TPC-H Q1 | 505.3 ms | 218.3 ms | 30.0 ms | 2.3x faster |

Decoding alone, with no operators above it:

| Columns | median | rows/s | compressed MB/s |
|---|---:|---:|---:|
| all 16 | 772.9 ms | 7.8 M | 270 |
| `l_quantity` | 20.8 ms | 288 M | 218 |

- Against single-threaded DuckDB this is 1.8x to 3.1x slower, inside the PRD's "within roughly 5x".
- Against DuckDB on all 12 cores it is 6x to 25x slower; this table is one thread; see thread scaling below.
- Strings are the bottleneck: `l_comment` alone takes 108 ms of the 509 ms its columns take one by one.
- A dictionary string is copied into every row it appears in; DuckDB keeps dictionary vectors.
- All 16 columns together take 773 ms against 509 ms one at a time; the gap is allocation and GC.
- Q6 reads 4 of 16 columns and skips no row group: `lineitem` is not sorted by ship date.

## Thread scaling, scale factor 1

`columnar.bench.ScalingBenchmark` runs the same SQL at 1, 2, 4 and 8 threads,
then in DuckDB with one thread and with its default of 12. 5 warmups, 9
measured runs, `-XX:+AlwaysPreTouch -XX:+UseParallelGC`, Apple M4 Pro (8
performance and 4 efficiency cores), hot cache, measured 2026-12-18. It refuses
to print unless every thread count returns the same rows in the same order.

In memory, `-Xms12g -Xmx12g`:

| Query | 1 thread | 2 | 4 | 8 | DuckDB, 1 | DuckDB, 12 |
|---|---:|---:|---:|---:|---:|---:|
| Q1 | 308.1 ms | 1.93x | **3.80x** | 7.41x, 41.6 ms | 176.4 ms | 20.3 ms |
| Q3 | 81.9 ms | 1.81x | **3.06x** | 4.71x, 17.4 ms | 22.3 ms | 7.3 ms |
| Q6 | 22.4 ms | 2.00x | **3.53x** | 6.07x, 3.7 ms | 14.3 ms | 3.3 ms |
| Q12 | 94.8 ms | 1.89x | **3.59x** | 6.61x, 14.4 ms | 69.7 ms | 10.9 ms |
| Q14 | 27.2 ms | 1.55x | **2.11x** | 2.58x, 10.6 ms | 15.7 ms | 6.0 ms |
| `GROUP BY`, 1.5M keys | 194.1 ms | 1.37x | **1.60x** | 1.74x, 111.6 ms | | |
| Sort, 0.9M rows | 204.3 ms | 1.67x | **2.00x** | 2.03x, 100.5 ms | | |
| Top 100 of 6M | 7.2 ms | 1.53x | **2.28x** | 4.31x, 1.7 ms | | |

From Parquet, 49 row groups, `-Xms8g -Xmx8g`:

| Query | 1 thread | 2 | 4 | 8 | DuckDB, 1 | DuckDB, 12 |
|---|---:|---:|---:|---:|---:|---:|
| Q1 | 512.9 ms | 1.94x | **3.69x** | 6.91x, 74.2 ms | 230.8 ms | 30.0 ms |
| Q3 | 189.5 ms | 1.85x | **3.20x** | 4.97x, 38.2 ms | 91.5 ms | 17.7 ms |
| Q6 | 109.4 ms | 1.95x | **3.70x** | 6.85x, 16.0 ms | 61.3 ms | 9.0 ms |
| Q12 | 270.0 ms | 1.92x | **3.61x** | 6.38x, 42.3 ms | 61.7 ms | 11.7 ms |
| Q14 | 130.3 ms | 1.81x | **3.03x** | 4.74x, 27.5 ms | 78.8 ms | 14.5 ms |
| `GROUP BY`, 1.5M keys | 209.3 ms | 1.31x | **1.58x** | 1.59x, 131.5 ms | | |
| Sort, 0.9M rows | 250.1 ms | 1.60x | **2.01x** | 2.09x, 119.8 ms | | |
| Top 100 of 6M | 58.2 ms | 1.91x | **3.58x** | 6.50x, 9.0 ms | | |

- Scans with small results scale best: Q1 and Q6 reach 3.5x to 3.8x at 4 threads.
- The large `GROUP BY` stalls at 1.6x to 1.7x: 1.5M groups are merged on one thread.
- The sort stalls at 2x: its runs are merged on one thread.
- Q14 in memory gains least of the TPC-H queries; its join table is built on one thread.
- On one thread DuckDB is 1.4x to 3.7x faster in memory and 1.7x to 4.4x from Parquet.
- This engine's 8 threads against DuckDB's 12: DuckDB is 1.1x to 2.4x faster in memory, 1.8x to 3.6x from Parquet.
- The last three rows have no DuckDB time, because fetching large results over JDBC would dominate it.
- A first Parquet run gave Q1 2.5x at 4 threads with a wide spread; three reruns and the run above gave 3.7x.
- Garbage collection was not the cause: young pauses totalled 28 ms over a whole Q1 benchmark.

### Peak heap

Heap growth over one query, from the same benchmark with `-Xmn64m
-XX:-UseTLAB`, so at most a small young generation of garbage is waiting:

| Query | source | 1 thread | 2 | 4 | 8 |
|---|---|---:|---:|---:|---:|
| Q1, 4 groups | memory | 1 MB | 3 | 5 | 7 |
| `GROUP BY`, 1.5M keys | memory | 270 MB | 425 | 463 | 487 |
| Sort, 0.9M rows | memory | 112 MB | 144 | 144 | 143 |
| Q1, 4 groups | Parquet | 55 MB | 272 | 545 | 615 |
| `GROUP BY`, 1.5M keys | Parquet | 322 MB | 458 | 560 | 620 |

- Private hash tables cost 1.8x the heap at 8 threads here, not 8x.
- `lineitem` is ordered by order key, so workers rarely share a group; scattered keys would cost more.
- From Parquet each worker also holds one decoded row group, which is most of Q1's growth.
- These are upper bounds: garbage promoted out of the young generation still counts.

## What this does and does not show

It shows what **batch-at-a-time execution with compiled kernels** buys over a
row-at-a-time interpreter reading the same columnar storage. The plan, the
data and the predicate are identical; only the execution model changes.

Neither figure is attributable to SIMD alone. `ROW_TUNED` walks the expression
tree once per row and boxes every intermediate value the interpreter produces,
so the gap also includes the interpretation and allocation that batching
removes. Separating those two effects would need a fourth engine that compiles
per-row code, which does not exist here. "12.4x from vectorized execution over
a row-at-a-time interpreter" is what was measured; "12x from vectorization"
would overstate it.

Two more things help the vectorized engine on Q6, and are worth naming:

- Selections narrow in place; a filter never copies a column.
- `lineitem` has no nulls, so every kernel takes its no-null fast path.

Not yet measured: any SF1 speedup other than Q6, cold cache,
outer or semi joins, or a sort or join build side large enough to need spilling.
