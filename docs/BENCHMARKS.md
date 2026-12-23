# Benchmarks

Every number below comes from one run of `benchmarks/scripts/run_all.sh` on
2026-12-23, at commit `9d9ee4e`. Running that script again regenerates every
table here and every chart in the README. Nothing is estimated.

## Method

- Apple M4 Pro, 8 performance and 4 efficiency cores, 24 GB, macOS 27.3, on AC power.
- OpenJDK 21.0.12.1 (Zulu 21.52), `-XX:+AlwaysPreTouch -XX:+UseParallelGC`, fixed heap per run.
- TPC-H at scale factor 1: 6,001,215 `lineitem` rows. The batch-size sweep alone uses SF0.1.
- Tables are loaded before timing starts; 5 warmup runs are discarded, then 9 are measured.
- Each figure is the median; the script's raw output also records min and max.
- Every benchmark refuses to print when engines, settings or thread counts disagree on the rows.
- All file numbers are hot cache: the files were read or written just before.
- One query thread unless a table says otherwise. DuckDB 1.5.6 runs in process, over JDBC.
- Background apps were idle but open; the run waited for a system update to finish first.

```
./benchmarks/scripts/gen_tpch.sh 0.1 1   # once; run_all.sh also does it
./benchmarks/scripts/run_all.sh          # about 20 minutes
./benchmarks/scripts/run_all.sh --quick  # SF0.1 and two runs, to test the script
```

Raw output lands in `benchmarks/results/`, charts and flame graphs in `docs/img/`.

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

## E1: three engines, one thread, SF1

`EngineBenchmark` binds each query from SQL and runs the same optimized plan on
every engine, from tables in memory.

| Query | `ROW_BOXED` | `ROW_TUNED` | `VECTOR` | vs tuned | vs boxed |
|---|---:|---:|---:|---:|---:|
| Q1 | 1,517.4 ms | 1,190.2 ms | 301.4 ms | **3.95x** | 5.04x |
| Q3 | 1,067.1 ms | 292.8 ms | 79.9 ms | **3.67x** | 13.4x |
| Q6 | 854.4 ms | 298.5 ms | 21.9 ms | **13.7x** | 39.1x |
| Q12 | 1,145.9 ms | 386.5 ms | 102.0 ms | **3.79x** | 11.2x |
| Q14 | 868.7 ms | 221.6 ms | 26.7 ms | **8.29x** | 32.5x |
| Sort, all of `lineitem` | 7,767.3 ms | 7,405.0 ms | 3,912.7 ms | **1.89x** | 1.99x |
| Same sort, `LIMIT 10` | 704.7 ms | 65.6 ms | 10.4 ms | **6.29x** | 67.6x |

![Speedup of VECTOR over each row engine](img/e1-engines.png)

- The PRD's goal was 3x over `ROW_TUNED` on Q1 and Q6; both clear it, Q1 by the smallest margin.
- It called 10x over `ROW_BOXED` plausible: Q6 reaches 39x, but Q1 only 5.0x, for the reasons below.
- The sort gains least: it is mostly moving and comparing data, which batching does not remove.
- The row engines' sort times vary from 6.3 s to 8.6 s run to run; the vector sort's vary by 8%.

## Why Q1 gains 3.95x where Q6 gains 13.7x

**Selectivity.** Q6 keeps 114,160 of 6,001,215 rows, 1.9%; Q1 keeps
5,916,591, 98.6%, both counted at SF1. Q6's kernel chain discards almost every
row on the first comparison. Q1's filter discards almost nothing, so every row
reaches the aggregate.

**Grouping is per row in both engines.** The JFR profile (E9) shows where Q1's
vector time goes: 43.5% folding the eight aggregates into per-group arrays,
and 48% finding each row's group, of which 33.8% is the byte comparison of the
two string keys. Batching makes the loop around that probe cheaper; it does not
remove the probe.

**The row engine's own overhead is in the profile too.** 34.1% of
`ROW_TUNED`'s Q1 time is `IdentityHashMap.get`: the interpreter looks up each
column binding and each node's type in a map on every row. A row engine that
resolved those once per plan would be faster, so part of the 3.95x is a
weakness of this baseline, not a strength of batching. That is the fairest
reading of the figure, and the flame graphs show it directly:

![Q1 on ROW_TUNED](img/e9-q1-row-tuned.svg)

![Q1 on VECTOR](img/e9-q1-vector.svg)

## E2: batch size, SF0.1

`BatchSizeBenchmark` runs the vector engine at each batch size, from a copy of
the tables cut to that size. 3 warmups and 5 measured runs.

| Rows per batch | 1 | 16 | 64 | 256 | 1,024 | 4,096 | 16,384 |
|---|---:|---:|---:|---:|---:|---:|---:|
| Q1 | 77.2 ms | 34.6 | 37.6 | 31.4 | 30.1 | 30.1 | 30.2 |
| Q6 | 68.1 ms | 13.4 | 5.3 | 2.9 | 2.9 | 2.4 | 2.3 |
| Q3 | 92.3 ms | 24.6 | 14.3 | 9.5 | 8.9 | 7.8 | 7.7 |

![Run time against batch size](img/e2-batch-size.png)

- One-row batches cost 30x on Q6, 12x on Q3 and 2.6x on Q1, whose per-row hashing dominates anyway.
- The curve flattens by 256 rows: call overhead is amortized there.
- No cache penalty appears up to 16,384 rows; at 1,024, Q6 and Q3 take 16-25% longer than there.
- The PRD expected a sweet spot near 1,024. This run does not show one, so the default of 1,024 is a safe choice, not a measured optimum.

## E3: reading 2 of 16 columns, SF1

`ProjectionBenchmark` sums `l_quantity` and `l_extendedprice` from a file, once
reading only those two columns and once reading all 16, as a row store would.

| File | 2 columns | all 16 | time saved | bytes saved |
|---|---:|---:|---:|---:|
| colfile | 23.7 ms, 54.0 MB | 404.0 ms, 398.1 MB | **17.0x** | 7.4x |
| Parquet | 62.9 ms, 39.1 MB | 670.5 ms, 208.4 MB | **10.7x** | 5.3x |

Reading the first k columns of the schema:

| Columns | 1 | 2 | 4 | 8 | 16 |
|---|---:|---:|---:|---:|---:|
| colfile | 20.4 ms, 18.0 MB | 30.0 ms, 66.0 MB | 45.5 ms, 87.7 MB | 78.0 ms, 153.7 MB | 411.6 ms, 398.1 MB |
| Parquet | 19.3 ms, 9.4 MB | 52.1 ms, 37.5 MB | 93.5 ms, 51.5 MB | 177.4 ms, 96.6 MB | 661.3 ms, 208.4 MB |

- Bytes read grow with the columns requested, as the PRD's goal asks.
- They are not proportional to the count: the last eight columns, with all five strings, are 61% of the colfile.
- Time grows faster than bytes past 8 columns, because strings cost more to decode than numbers.

## E4: encodings, SF1

`EncodingBenchmark` writes `lineitem` four times: every chunk PLAIN, dictionary
wherever it applies, RLE wherever it applies, and the default, which keeps each
chunk's smallest encoding. Scan time reads and decodes one column from all 46
row groups. 3 warmups, 5 measured runs.

| Column | PLAIN | dictionary | RLE | default picks |
|---|---:|---:|---:|---|
| l_orderkey | 48.0 MB, 8.6 ms | 24.0 MB, 7.7 ms | 18.0 MB, 17.4 ms | RLE |
| l_partkey | 48.0 MB, 8.4 ms | does not apply | does not apply | PLAIN |
| l_suppkey | 48.0 MB, 9.2 ms | 15.7 MB, 5.6 ms | does not apply | dictionary |
| l_linenumber | 48.0 MB, 9.3 ms | 6.0 MB, 5.2 ms | does not apply | dictionary |
| l_quantity | 48.0 MB, 9.4 ms | 6.0 MB, 5.3 ms | does not apply | dictionary |
| l_extendedprice | 48.0 MB, 9.2 ms | does not apply | does not apply | PLAIN |
| l_discount | 48.0 MB, 9.1 ms | 6.0 MB, 5.5 ms | does not apply | dictionary |
| l_tax | 48.0 MB, 9.3 ms | 6.0 MB, 5.5 ms | does not apply | dictionary |
| l_returnflag | 30.0 MB, 7.0 ms | 6.0 MB, 20.6 ms | 18.9 MB, 37.6 ms | dictionary |
| l_linestatus | 30.0 MB, 6.8 ms | 6.0 MB, 19.7 ms | 7.4 MB, 27.9 ms | dictionary |
| l_shipdate | 24.0 MB, 4.9 ms | 12.5 MB, 6.2 ms | does not apply | dictionary |
| l_commitdate | 24.0 MB, 5.2 ms | 12.5 MB, 6.0 ms | does not apply | dictionary |
| l_receiptdate | 24.0 MB, 5.2 ms | 12.5 MB, 6.0 ms | does not apply | dictionary |
| l_shipinstruct | 96.0 MB, 18.0 ms | 6.0 MB, 36.0 ms | does not apply | dictionary |
| l_shipmode | 49.7 MB, 10.2 ms | 6.0 MB, 29.7 ms | does not apply | dictionary |
| l_comment | 183.0 MB, 33.3 ms | does not apply | does not apply | PLAIN |
| **file** | **844.9 MB** | **404.2 MB** | **781.2 MB** | **398.2 MB** |

- The default file is 2.1x smaller than all-PLAIN, and written in 2.1 s.
- Dictionary 8-byte numbers decode 1.6x to 1.8x faster than PLAIN: one byte per row instead of eight.
- Dictionary dates decode 1.2x slower: more than 256 distinct values per group need two-byte codes.
- Dictionary strings decode 2.0x to 3.0x slower than PLAIN, though up to 16x smaller.
- The cause is in the decoder: it copies the string into every row it appears in, as E8 found for Parquet.
- RLE shrinks the sorted `l_orderkey` 2.7x but decodes 2x slower, since runs are about four rows long.
- The writer picks by size alone; a scan-heavy table would sometimes be faster with PLAIN strings.

## E5: zone maps, sorted and unsorted, SF1

`ZoneMapBenchmark` writes `lineitem` as generated and again sorted by
`l_shipdate`, both in 46 row groups of 131,072 rows, then runs each query with
zone maps off and on.

| Query | as generated | sorted, maps off | sorted, maps on |
|---|---:|---:|---:|
| Q6, one year | 44.9 ms, 46 of 46 groups | 35.8 ms, 46 of 46 | **12.8 ms, 8 of 46** |
| One month of ship dates | 25.0 ms, 46 of 46 | 16.0 ms, 46 of 46 | **1.1 ms, 2 of 46** |
| `l_quantity < 2` | 7.1 ms, 46 of 46 | 7.1 ms, 46 of 46 | 7.1 ms, 46 of 46 |

- On the generated order zone maps skip nothing: every group's date range covers the query's.
- Sorted, Q6 reads 8 of 46 groups and runs 3.5x faster; a month reads 2 and runs 23x faster.
- A filter on a column the data is not sorted by gets nothing from sorting.
- The sorted file reads fewer bytes even with maps off, 60.1 MB against 72.5 MB for Q6, since sorted dates compress better.

## E6: thread scaling, SF1

`ScalingBenchmark` runs each query at 1, 2, 4 and 8 threads. Every thread
count must return one thread's rows in one thread's order.

In memory, `-Xms12g`:

| Query | 1 thread | 2 | 4 | 8 |
|---|---:|---:|---:|---:|
| Q1 | 324.9 ms | 2.05x | **3.88x** | 7.81x, 41.6 ms |
| Q3 | 83.4 ms | 1.79x | **3.00x** | 4.70x, 17.8 ms |
| Q6 | 24.3 ms | 2.00x | **3.66x** | 6.55x, 3.7 ms |
| Q12 | 100.9 ms | 1.93x | **3.63x** | 6.83x, 14.8 ms |
| Q14 | 29.3 ms | 1.59x | **2.20x** | 2.78x, 10.5 ms |
| `GROUP BY l_orderkey`, 1.5M groups | 191.4 ms | 1.28x | **1.51x** | 1.70x, 112.7 ms |
| Sort, 0.9M rows | 191.2 ms | 1.55x | **1.83x** | 1.84x, 103.9 ms |
| Top 100 of 6M | 7.4 ms | 1.48x | **2.64x** | 4.11x, 1.8 ms |

From Parquet, 49 row groups, `-Xms8g`:

| Query | 1 thread | 2 | 4 | 8 |
|---|---:|---:|---:|---:|
| Q1 | 535.3 ms | 1.95x | **3.72x** | 7.13x, 75.1 ms |
| Q3 | 186.3 ms | 1.84x | **3.19x** | 5.00x, 37.3 ms |
| Q6 | 109.7 ms | 1.94x | **3.66x** | 6.85x, 16.0 ms |
| Q12 | 273.7 ms | 1.93x | **3.61x** | 6.40x, 42.8 ms |
| Q14 | 134.2 ms | 1.85x | **3.12x** | 4.88x, 27.5 ms |
| `GROUP BY l_orderkey`, 1.5M groups | 207.5 ms | 1.29x | **1.57x** | 1.79x, 116.2 ms |
| Sort, 0.9M rows | 251.8 ms | 1.60x | **2.01x** | 2.06x, 122.3 ms |
| Top 100 of 6M | 58.3 ms | 1.88x | **3.54x** | 6.41x, 9.1 ms |

![Speedup over one thread](img/e6-scaling.png)

- The PRD's goal was about 3x at 4 threads on scan-heavy queries: Q1, Q6 and Q12 reach 3.6x to 3.9x.
- The large `GROUP BY` stops near 1.7x: 1.5M groups are merged on one thread.
- The sort stops near 2x: its runs are merged on one thread.
- Q14 in memory gains least of the TPC-H queries; its join table is built on one thread.
- Each of these three has a step on one thread; that fits the curves, though it was not profiled.

### Peak heap

Heap growth over one run, measured in a separate pass with `-Xmn64m
-XX:-UseTLAB` so little garbage is waiting. These are upper bounds.

| Query | source | 1 thread | 2 | 4 | 8 |
|---|---|---:|---:|---:|---:|
| Q1, 4 groups | memory | 1 MB | 3 | 5 | 8 |
| `GROUP BY`, 1.5M groups | memory | 278 MB | 438 | 461 | 484 |
| Sort, 0.9M rows | memory | 112 MB | 140 | 145 | 145 |
| Q1, 4 groups | Parquet | 55 MB | 221 | 560 | 630 |
| `GROUP BY`, 1.5M groups | Parquet | 322 MB | 446 | 551 | 608 |

- Private hash tables cost 1.7x the heap at 8 threads here, not 8x.
- `lineitem` is ordered by order key, so workers rarely share a group; scattered keys would cost more.
- From Parquet each worker also holds a decoded row group, which is most of Q1's growth.

## E7: the same queries in DuckDB, SF1

From the E6 run, DuckDB at one thread and at its default of 12:

| Query | this engine, 1 | DuckDB, 1 | this engine, 8 | DuckDB, 12 |
|---|---:|---:|---:|---:|
| Q1, memory | 324.9 ms | 184.0 ms | 41.6 ms | 20.5 ms |
| Q3, memory | 83.4 ms | 23.8 ms | 17.8 ms | 7.4 ms |
| Q6, memory | 24.3 ms | 14.8 ms | 3.7 ms | 3.1 ms |
| Q12, memory | 100.9 ms | 71.2 ms | 14.8 ms | 10.8 ms |
| Q14, memory | 29.3 ms | 16.3 ms | 10.5 ms | 6.1 ms |
| Q1, Parquet | 535.3 ms | 226.3 ms | 75.1 ms | 29.3 ms |
| Q3, Parquet | 186.3 ms | 91.1 ms | 37.3 ms | 17.0 ms |
| Q6, Parquet | 109.7 ms | 61.1 ms | 16.0 ms | 9.0 ms |
| Q12, Parquet | 273.7 ms | 63.6 ms | 42.8 ms | 12.6 ms |
| Q14, Parquet | 134.2 ms | 78.6 ms | 27.5 ms | 14.5 ms |

- On one thread DuckDB is 1.4x to 3.5x faster in memory, and 1.7x to 4.3x from Parquet.
- The PRD called within roughly 5x of DuckDB a good result; every query is inside it.
- Q3 in memory is the widest gap, 3.5x; Q12 from Parquet is 4.3x.
- With threads, DuckDB on 12 cores is 1.2x to 2.4x faster than this engine on 8 in memory.
- DuckDB's times include fetching the result over JDBC; every result here is under 200 rows.

## E8: Parquet scan against DuckDB's, SF1

`ParquetBenchmark` reads DuckDB's SF1 `lineitem.parquet` (49 row groups,
Snappy, 208.4 MB) with this reader and with DuckDB's, through the same SQL.

| Workload | this reader | DuckDB, 1 thread | DuckDB, 12 threads | DuckDB 1 thread is |
|---|---:|---:|---:|---:|
| `sum(l_quantity)` | 25.3 ms | 11.3 ms | 3.4 ms | 2.2x faster |
| `min` of all 16 columns | 1,400.2 ms | 464.5 ms | 57.0 ms | 3.0x faster |
| TPC-H Q6 | 114.3 ms | 63.5 ms | 10.6 ms | 1.8x faster |
| TPC-H Q1 | 545.5 ms | 225.4 ms | 32.0 ms | 2.4x faster |

Decoding alone, with no operators above it:

| Columns | median | rows/s | compressed MB/s |
|---|---:|---:|---:|
| all 16 | 537.6 ms | 11.2 M | 388 |
| `l_quantity` | 20.5 ms | 293 M | 222 |

- This table is one thread of this engine; E6 and E7 have the threaded numbers.
- Strings are the bottleneck: a dictionary string is copied into every row it appears in.
- DuckDB keeps dictionary vectors instead, as E4 shows would help here too.

## Optimizer rules, SF1

`OptimizerBenchmark` times each query on `VECTOR` with all rules on, all off,
and each rule off alone.

| Query | all on | all off | `fold` off | `pushdown` off | `buildside` off | `prune` off |
|---|---:|---:|---:|---:|---:|---:|
| Q1 | 316.8 ms | 312.8 | 310.8 | 311.5 | 311.4 | 310.7 |
| Q3 | 80.4 ms | 3,781.5 | 78.5 | 374.5 | 180.7 | 128.9 |
| Q6 | 23.5 ms | 23.3 | 23.4 | 23.2 | 23.3 | 23.2 |
| Q12 | 101.4 ms | 1,537.9 | 101.7 | 358.4 | 101.5 | 114.9 |
| Q14 | 28.0 ms | 1,200.8 | 27.1 | 244.4 | 27.6 | 68.3 |

The same SQL over `lineitem.cqf`, whose scan reads every column unless pruned:

| Query | prune on | prune off |
|---|---:|---:|
| Q6 | 48.9 ms, 72.5 MB | 412.8 ms, 398.1 MB |
| Q1 | 401.4 ms, 90.5 MB | 681.5 ms, 398.1 MB |

- Q3 with no rules is 47x slower: every join carries all columns of all rows.
- Pushdown alone is worth 4.7x on Q3, 3.5x on Q12 and 8.7x on Q14.
- Building from the smaller side is worth 2.2x on Q3, and pruning 1.6x on Q3 and 2.4x on Q14.
- Q1 and Q6 read one table with every filter already on it, so no rule changes them.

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

## What this does and does not show

It shows what **batch-at-a-time execution with compiled kernels** buys over a
row-at-a-time interpreter reading the same columnar storage. The plan, the
data and the predicate are identical; only the execution model changes.

Neither figure is attributable to SIMD alone. `ROW_TUNED` walks the expression
tree once per row, boxes intermediate values, and resolves bindings through a
map on every row, so the gap also includes interpretation and allocation that
batching removes. Separating those effects would need a fourth engine that
compiles per-row code, which does not exist here. "13.7x from vectorized
execution over a row-at-a-time interpreter" is what was measured; "13.7x from
vectorization" would overstate it.

Two more things help the vectorized engine on Q6, and are worth naming:

- Selections narrow in place; a filter never copies a column.
- `lineitem` has no nulls, so every kernel takes its no-null fast path.

Not measured: cold cache, SF10, outer or semi joins, or a sort or join build
side large enough to need spilling. There are no JMH microbenchmarks of single
kernels; every figure is a whole query through the `Engine`.
