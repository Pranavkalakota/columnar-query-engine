# ColumnarDB

An analytical query engine written from scratch in Java. The goal is to store
tables in a columnar file format, read Parquet, accept a subset of SQL, optimize
the plan, and execute it with vectorized (batch-at-a-time) operators.

This is the read-and-query half of a database. The write-and-storage half is a
separate project: an LSM-tree storage engine with a WAL, SSTables, bloom
filters, and compaction.

## Why vectorized execution

Analytical queries touch a few columns across a huge number of rows. Two
things make a naive engine slow:

1. **Row storage reads too much.** A table with 16 columns where the query
   needs 2 still reads all 16 off disk and through the CPU cache. A columnar
   layout reads only the 2 that matter, and similar values stored next to each
   other compress far better.
2. **Row-at-a-time execution wastes the CPU.** The Volcano model calls
   `next()` once per row per operator: a virtual call, boxed values, and an
   unpredictable branch for every single row. Vectorized execution pushes
   batches of ~1024 values through tight loops over primitive arrays, which
   amortizes the call overhead and lets the JIT do its job.

This is the design behind DuckDB, ClickHouse, and Velox. The original paper is
MonetDB/X100 (Boncz, Zukowski, Nes, CIDR 2005).

## Status

Work in progress. What is in the repository so far:

- Typed columnar vectors over primitive arrays, with null bitmaps
- Recycled batches, narrowed by a selection vector rather than copied
- Strings as one UTF-8 byte pool plus offsets, not an object per value
- Types, promotion rules, fields, schemas, and date conversions
- A zero-copy loader for TPC-H `.tbl` and CSV, reading fields as byte ranges
- In-memory tables, so a file is parsed once and scanned repeatedly
- DuckDB wired in as a differential-testing oracle, with result comparison
- TPC-H data generation at any scale factor, as Parquet and `.tbl`
- An expression tree, and two row-at-a-time engines over it
- Scan, filter and ungrouped aggregation on all three engines
- A vectorized filter that compiles a conjunction into a chain of kernels
- Hash `GROUP BY` on int, date, long and string keys
- COUNT, SUM, AVG, MIN and MAX, grouped or not, on every engine
- Arithmetic expressions compiled to kernels, plus NOT, negation and IS NULL
- A row-at-a-time `GROUP BY`, so the vectorized one has a baseline
- `ORDER BY` on both engines, with DuckDB's NULL and string ordering
- Inner hash joins and `LIMIT` on both engines, enough to run TPC-H Q3
- TopN for `ORDER BY` with `LIMIT`, keeping n rows instead of sorting all
- `CASE`, `IN` and `LIKE` on every engine, enough to run TPC-H Q12 and Q14
- A logical plan API and an `Engine` that runs one plan on any engine
- A checksummed columnar file with PLAIN, dictionary and RLE encodings
- Zone-map pruning, tested on 10,000 random predicates
- Colfile scans that read only the columns a plan names
- A hand-written SQL lexer, parser and binder; errors give line and column
- A SQL prompt with `EXPLAIN`, dot-commands and aligned result tables
- Expressions without a vector kernel run row by row inside the vector plan
- 221 hand-written and 1,000 random SQL queries checked against DuckDB
- An optimizer: constant folding, predicate pushdown, column pruning, build side
- Every optimizer rule switches off alone; results never change, on every query
- `EXPLAIN` with estimated rows per operator, checked against golden files
- A hand-written Parquet reader: Thrift footer, RLE levels, dictionaries, v1 and v2 pages
- Every value of SF0.1 TPC-H Parquet matches DuckDB; unsupported features fail by name
- Parquet statistics skip row groups, tested on 10,000 random predicates
- Morsel-driven parallel scans, joins, aggregates, sorts and TopN on any thread count
- Every thread count returns one thread's rows in one thread's order, 100 runs each
- A failed worker cancels the rest, and the query rethrows its error without hanging
- One script reruns all nine benchmark experiments, with charts and JFR flame graphs

**Measured, at scale factor 1** (6,001,215 lineitem rows, in memory, one
thread, 2026-12-23). TPC-H Q1, Q3, Q6, Q12 and Q14 run on all three engines,
which agree on every output and match DuckDB:

| Query | `ROW_BOXED` | `ROW_TUNED` | `VECTOR` | vector speedup |
|---|---:|---:|---:|---:|
| Q6 | 854.4 ms | 298.5 ms | 21.9 ms | **13.7x** over tuned |
| Q1 | 1,517.4 ms | 1,190.2 ms | 301.4 ms | **3.95x** over tuned |
| Q3, two joins | 1,067.1 ms | 292.8 ms | 79.9 ms | **3.67x** over tuned |
| Q12, join and CASE | 1,145.9 ms | 386.5 ms | 102.0 ms | **3.79x** over tuned |
| Q14, join, CASE and LIKE | 868.7 ms | 221.6 ms | 26.7 ms | **8.29x** over tuned |
| Sort, 6M rows | 7,767.3 ms | 7,405.0 ms | 3,912.7 ms | **1.89x** over tuned |
| Same sort, `LIMIT 10` | 704.7 ms | 65.6 ms | 10.4 ms | **6.29x** over tuned |

![Speedup of VECTOR over each row engine](docs/img/e1-engines.png)

With 4 threads Q1 runs **3.9x** faster than on one, Q6 **3.7x** and Q12 **3.6x**; with 8, Q1 runs **7.8x** faster.

DuckDB on one thread is **1.4x to 3.5x** faster than this engine on one, inside the PRD's goal of roughly 5x.

Reading 2 of 16 columns from the colfile takes 23.7 ms and 54 MB, against 404 ms and 398 MB for all 16.

Sorted by ship date, zone maps let a one-month filter read 2 of 46 row groups, 23x faster than unsorted.

The gap between the queries is the interesting part. Q6's filter keeps 1.9%
of rows, so the kernel chain discards almost everything before the aggregate
runs. Q1's keeps 98.6%, and every surviving row still needs a hash probe that
batching cannot remove: JFR puts 48% of Q1's vector time in finding each row's
group, most of it comparing the two string keys. 13.7x is what vectorization
buys on a selective scan; 3.7x to 4x is what it buys when hashing dominates, in
a join or a `GROUP BY`; Q14 sits between, at 8.3x, because its filter drops
most rows before a small join; 1.9x is what it buys on a sort, which is mostly
moving and comparing data. With `LIMIT 10`, TopN runs that sort 375x faster
than sorting everything.

The tuned row engine interprets the expression tree once per row, and 34% of
its Q1 time is a map lookup per expression node per row, so these figures measure
batching against a row interpreter, not SIMD alone. Method, hardware, all nine
experiments and the rest of the caveats are in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

## Three execution engines, one plan

All three engines run scans, filters, hash joins, grouped and ungrouped
aggregation, sorts and limits today. They share the expression tree and the same in-memory batches, so only
the physical operators differ, which isolates the single variable the
benchmark is about: the execution model.

| Engine | Description | Why it exists |
|---|---|---|
| `ROW_BOXED` | Volcano model, `Object[]` rows, interpreted expressions | the textbook baseline |
| `ROW_TUNED` | Volcano model, primitive getters, type-specialized expressions | the honest baseline |
| `VECTOR` | Batch-at-a-time with selection vectors and kernels | the point of the project |

Speedups are reported against both row engines, not just the boxed one.

**The optimizer, at scale factor 1** (`VECTOR`, from SQL): Q3 runs in 80.4 ms
with every rule on and 3,782 ms with every rule off. Pushdown alone is worth
4.7x on Q3 and 8.7x on Q14. Pruning cuts Q6's read from the colfile from
398.1 MB to 72.5 MB. Details in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

## Correctness approach

DuckDB runs every test query as an oracle, in process over JDBC. A feature
without a differential test is not done.

`EquivalenceMatrixTest` puts 21 queries, TPC-H Q1, Q3, Q6, Q12 and Q14 plus fifteen over
synthetic tables full of NULLs, through all three engines at nine batch sizes
(1, 2, 3, 7, 64, 1000, 1024, 1025, 65536), from memory, from Parquet and from a
colfile with zone maps on and off, then again with all optimizer rules off, with
each rule off alone, and on 2, 3, 8 and 32 threads: 3,864 cells, each checked against DuckDB. Most real bugs
show up as one failing cell there rather than in a hand-written test.

SQL gets the same treatment. `SqlOracleTest` binds 221 hand-written queries
over random tables with NULLs and checks each against DuckDB on every engine,
under every optimizer setting, and every TPC-H query runs from its SQL text.
`RandomSqlTest` adds 1,000 generated queries per build; 20,000 have passed on
every engine and every optimizer setting. The parser is fuzzed with random
token soup and mutated TPC-H queries, which must parse or raise `SqlException`.

## Build

Requires JDK 21 or newer and Maven.

```
mvn test
```

## Demo

```
./demo.sh      # SF0.1; generates the data on the first run
./demo.sh 1    # SF1, 6 million lineitem rows, 8 GB heap
```

It runs TPC-H Q1, Q3, Q6, Q12 and Q14 on all three engines, checks every
result against DuckDB, then times Q6 on each engine. From a fresh clone at
SF0.1 the whole run takes about 15 seconds.

## SQL prompt

```
./sql.sh       # SF0.1; generates the data on the first run
```

```
columnar> SELECT l_shipmode, count(*) FROM lineitem
     ...> GROUP BY 1 ORDER BY 2 DESC LIMIT 3;
+------------+--------------+
| l_shipmode | count_star() |
+------------+--------------+
| SHIP       |        85988 |
| MAIL       |        85954 |
| TRUCK      |        85953 |
+------------+--------------+
3 rows
Run time: 22.3 ms on vector
```

The grammar is `SELECT [DISTINCT] ... FROM` with comma joins or `[INNER] JOIN
... ON`, then `WHERE`, `GROUP BY`, `HAVING`, `ORDER BY ... [NULLS FIRST|LAST]`
and `LIMIT`. Expressions cover arithmetic, comparisons, `AND`/`OR`/`NOT`,
`BETWEEN`, `IN`, `LIKE`, `IS [NOT] NULL`, `CASE`, `CAST` and
`SUM`/`COUNT`/`AVG`/`MIN`/`MAX`. `EXPLAIN` prints the optimized plan, with an
estimated row count per operator, instead of running it.

Dot-commands: `.tables`, `.schema <t>`, `.engine row|rowtuned|vector`,
`.batch <n>`, `.threads <n>`, `.timer on|off`, `.rule <name> on|off`, `.load tpch <dir>`,
`.load parquet <file> <name>`, `.help`, `.quit`. A Parquet table stays on disk
and is scanned from the file. The rules are `fold`, `pushdown`, `buildside` and `prune`. The vector
engine refuses `DOUBLE` group keys; the prompt runs such a query on `rowtuned`
and says so.

## Testing

```
mvn test                                  # all 6,156 tests, about 90 seconds
mvn test -Dtest=EquivalenceMatrixTest     # 21 queries x 184 configs vs DuckDB
mvn test -Dtest='*OracleTest'             # semantics pinned to DuckDB
mvn test -Dtest='Tpch*Test'               # TPC-H Q1, Q3, Q6, Q12, Q14 at SF0.01
mvn test -Dtest='Lexer*,*Parser*,Binder*,Sql*,Repl*'  # the SQL frontend
mvn test -Dtest=RandomSqlTest -Dsql.fuzz=20000  # 20,000 random queries
mvn test -Dtest='columnar.plan.optimizer.*Test,ExplainGoldenTest'  # the optimizer
mvn test -Dtest=ExplainGoldenTest -Dexplain.update=true  # rewrite EXPLAIN files
mvn test -Dtest='columnar.storage.parquet.*Test,ParquetSqlOracleTest'  # the Parquet reader
mvn test -Dtest='columnar.exec.parallel.*Test,Parallel*Test'  # threads and failures
./demo.sh 1                               # every query at SF1 vs DuckDB
```

Every test generates its own data; only `demo.sh` and the benchmarks read
`data/`. One script regenerates every benchmark figure in this README and in
`docs/BENCHMARKS.md`, charts and flame graphs included:

```
./benchmarks/scripts/run_all.sh           # SF1, about 20 minutes, plugged in
./benchmarks/scripts/run_all.sh --quick   # SF0.1, to check the script works
```

It records the hardware, JDK, flags and power source, then runs nine
experiments: the three engines, batch sizes, column projection, encodings,
zone maps, thread scaling with peak heap, DuckDB on the same queries, the
Parquet scan, and JFR profiles of Q1. Every benchmark refuses to print a
figure when engines, settings or thread counts disagree on the rows.

## Generating data

TPC-H data comes from DuckDB's `tpch` extension and is written as both Parquet
and pipe-delimited `.tbl`, so the same rows can be read through either path.

```
./benchmarks/scripts/gen_tpch.sh        # SF0.1 and SF1
./benchmarks/scripts/gen_tpch.sh 0.01   # one small scale factor
```

Output lands in `data/sf<factor>/` and is gitignored. SF0.1 is 133MB and takes
about 3 seconds; SF1 is roughly 1GB, so it is generated on demand.

Two details that exist to keep later comparisons honest. TPC-H's money columns
are `DECIMAL(15,2)` and this engine has no DECIMAL type, so they are cast to
`DOUBLE` at generation time — both the engine and the oracle then read
byte-identical data, instead of every comparison carrying a representation
difference that says nothing about correctness. And real dbgen ends every line
with a trailing `|`, which the generator reproduces: emitting cleaner files
would mean the loader never gets tested against the format it actually has
to read.

## Non-goals

No transactions or updates (bulk load only), no subqueries or window
functions, no nested Parquet types, no spill-to-disk, no cost-based optimizer,
no distributed execution. Beating DuckDB is not a goal either; the goal is to
land within a stated factor and explain the gap.

## Layout

```
src/main/java/columnar/
  types/      DataType, Schema, Field
  vector/     ColumnVector subclasses, VectorBatch, validity bitmaps
  storage/    in-memory tables, csv/ colfile/ parquet/
  expr/       expression tree, row evaluator, vectorized kernels
  plan/       logical plans
  exec/       row/ vec/ agg/ sort/ parallel/
  sql/        lexer, parser, AST, binder
  catalog/    named tables
  cli/        SQL prompt, result and plan printers
  tpch/       TPC-H schemas and loader
src/test/java/columnar/differential/
              DuckDB oracle, result comparator, equivalence matrix
```
