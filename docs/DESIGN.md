# Design decisions

Why the engine is built the way it is. Each entry records the alternative that
was rejected, because a decision without its rejected alternative is just a
description.

## Correctness comes from an oracle, not from assertions

DuckDB runs every test query in process over JDBC, and results must match. The
oracle was built first, before any engine code, because every later
definition of "done" is "agrees with DuckDB". A wrong comparator produces a
green suite that proves nothing, and the failure would surface much later as a
mystery.

It already paid for itself. DuckDB returns `SUM` over any integer type as
HUGEINT, which JDBC hands back as `BigInteger` — a class the normalizer did not
handle, so values fell through to `toString()`. Every integer `SUM` test would
have failed with "expected 3, got 3": a broken comparator wearing the costume
of an engine bug.

Semantics are checked rather than assumed, and the obvious guess has been wrong
more than once:

| Question | Answer, from the oracle |
|---|---|
| `INTEGER / INTEGER` | `DOUBLE`. `1/2` is `0.5`, and `1/0` is `Infinity`, not an error |
| `SUM(INTEGER)` | `HUGEINT`, not `BIGINT` |
| `DATE * 2` | rejected outright |
| An empty CSV field | `NULL`, for quoted `""` as well as an unquoted gap |
| `2023-02-29` | a hard error, not rolled into March |

## Result comparison matches multisets, it does not sort

Comparing unordered results by sorting both sides and walking them in lockstep
is broken, because **a tolerance is not a total order**. If a double differs in
its fifteenth digit, the two rows can sort to different positions and lockstep
comparison reports a mismatch that is not one.

So rows are bucketed by the columns that compare exactly — strings, dates,
integers — and scanned linearly only inside a bucket. A column counts as exact
only when no `Double` appears in it on *either* side, which keeps a column
that is integral on one side and approximate on the other out of the key. This
degrades to O(n²) on an all-float result set, which the query suite barely
produces.

## Types are an enum, and DATE is an int

Every type is unparameterized, so there is nothing for a record to carry and an
enum gives exhaustive `switch` for free. `DECIMAL` kept it that way: its one
parameter, the scale, lives on the `Field`, not the type, and its precision is
fixed at 18 digits.

DATE is days since 1970-01-01 in an `int`, negative before it, so it shares
storage with INT32 and date filters compile to the same integer comparison
kernels as any other int column. It is integral but deliberately *not* numeric:
comparing two dates is meaningful, multiplying them is not, and excluding it
from arithmetic promotion makes the binder reject that the way DuckDB does.

## Column lookup reports ambiguity rather than resolving it

A join of two tables that both have a `c` column produces a schema with two
`c` fields. Returning the first would make `SELECT c` silently read a column
the user did not mean, so lookup refuses instead. Lookup is case-insensitive
because unquoted SQL identifiers are.

## Vectors hold primitive arrays, not generics

`ColumnVector<T>` would erase to `Object` and box every value, which is the
exact overhead the project exists to remove. Instead a base class owns null
handling and capacity, and each subclass exposes its raw primitive array.
Type dispatch therefore happens **once per batch**, not once per row, because
the binder has already resolved every expression's type at plan time.

Vectors are recycled through `reset` rather than reallocated per batch. A fresh
array per batch would put the vector path back into the allocator, which is
half of what makes the row path slow.

## Nulls are a bitmap, with a flag to skip them

One bit per row rather than a `boolean[]`'s byte, so eight times as many rows
fit in a cache line. The larger win is a single `mayHaveNulls` flag: a kernel
reads it once per batch and runs a loop with no null handling at all when it is
clear.

The flag is deliberately **conservative**. It latches true on the first null
written and is never recomputed, because clearing it would mean scanning the
bitmap to save a branch. It means "might", not "does", and a stale true only
costs a slower loop.

`1 = valid` matches Arrow and Parquet, so Parquet definition levels map across
without inversion.

`BooleanVector` is a bitmap for the same reason plus one more: a SQL boolean
needs two facts per row, its value and whether it is known, and when both are
`long[]`, `a AND b` across 64 rows is a few word operations instead of 64
branches. Three-valued logic falls out of masking.

## Strings are two arrays, not a thousand objects

All UTF-8 bytes go in one `byte[]`, with an `int[]` of offsets of length n+1
marking boundaries. A batch of 1024 strings is two allocations rather than 1024
`String`s each wrapping its own array, and filters compare byte ranges in place
without allocating.

The cost is that values must be **appended in row order**, because a value's
position depends on the total length of everything before it. Loaders and scans
fill a batch in order anyway.

An empty string and a NULL are both zero bytes long, told apart only by the
validity bit. That distinction is load-bearing for TPC-H `.tbl` files.

## Filters narrow a selection vector, they do not copy

A filter does not build a new batch of the rows that passed. It writes their
indexes into an `int[]` and narrows the count. With five columns and 900 of
1024 rows surviving, copying would move 4,500 values; recording 900 indexes
touches no column data at all.

**This is a trade, not a free win.** Every downstream loop becomes
`values[selection[i]]` rather than `values[i]`, which is an indirection,
scatters cache access, and can stop the JIT auto-vectorizing a loop it would
otherwise unroll. Selection vectors pay off when few rows survive; compacting
into a dense batch pays off when most do and several operators run after.
Production engines switch between the two adaptively. This one always uses a
selection vector, which is a simplification worth stating rather than hiding.

A related trap, stated once because it has bitten every engine ever written:
**an empty batch is not end of stream.** A filter that rejects every row of a
batch must keep pulling from its child.

## The loader is zero-copy, except where correctness costs more

A field is handed back as a byte *range* into a shared buffer, valid only until
the next record is read. A VARCHAR goes straight into a string vector's byte
pool; integers and dates parse from the bytes directly.

Two deliberate choices:

- **Doubles take Clinger's exact fast path, and fall back to
  `Double.parseDouble` otherwise.** With at most 15 digits and at most 22 of
  them after the point, the digits fit exactly in a `long` and `10^f` is exact
  in a double, so one IEEE division is correctly rounded and gives the same bits
  `Double.parseDouble` would. Every TPC-H decimal qualifies. Anything else
  (exponents, NaN, longer digit strings) still goes through the JDK on a
  String, because correct rounding in general is genuinely hard and a near-miss
  would put every aggregate a few bits away from the oracle. Before this, a
  JFR profile of the SF1 `lineitem` load showed about 60% of allocation was a
  String, its `char[]` and a `FloatingDecimal` buffer for every double field:
  629 bytes allocated per row, down to 212 after, all of it primitive arrays
  allocated once per batch. The rejected alternative was multiplying by a
  cached reciprocal, `m * (1 / 10^f)`, which rounds twice; the bit-for-bit
  test catches that within a million random cases.
- **Date arithmetic is hand-rolled** rather than going through `LocalDate`,
  which would allocate per value across tens of millions of fields. Hand-rolled
  calendar maths is a classic source of off-by-one bugs, so the test checks
  every one of the 3.65 million days in the supported range against
  `LocalDate` instead of spot-checking a few.

Integer parsing accumulates **negatively**, the JDK's trick: `Long.MIN_VALUE`
has no positive counterpart, so a parser that builds a positive value and
negates it cannot represent it. Overflow is detected, never wrapped, because a
silently wrapped key is worse than a failed load.

## Materializing a table cannot reuse the loader's batch

The loader recycles one batch, resetting it per call, which is right for
streaming and wrong for materializing: keeping a reference to a recycled batch
would hand back the last chunk N times. So an in-memory table allocates a fresh
batch per chunk and accepts the memory, which is the point of holding a table
in memory at all.

Those batches outlive any one query, so consumers must treat column data as
immutable. An operator may set a selection on a batch, but that makes the batch
unsafe to share between two concurrent scans. That is a problem for whenever
parallel execution lands, noted here rather than discovered then.

## The row baseline reads the same columnar batches

The point of the benchmark is to isolate one variable: the execution model. So
the tuned row engine reads primitives straight out of the same column vectors
the vectorized engine uses, one row at a time, through a reused cursor. The
only difference is per-row virtual calls against tight batch loops, not the
data layout. A row baseline reading from some other structure would be
measuring two changes at once, and the resulting speedup would mean nothing.

The boxed engine is the other end of the scale: an `Object[]` per row with
interpreted expressions, which is the textbook Volcano model and where boxing
and allocation show up. Reporting a speedup against only that one would
flatter the result, which is why both exist.

Two details that keep the baseline honest rather than a strawman. The cursor is
reused across rows instead of allocated per row, so the scan does not invent
garbage the vectorized path avoids. And an expression resolves its column names
to indexes once, when the evaluator is built, rather than looking them up per
row; a baseline that did schema lookups inside the loop would lose for a reason
that has nothing to do with being row-at-a-time.

## A predicate compiles to a chain, not to a boolean vector

`a AND b AND c` never produces a boolean vector. Each conjunct is compiled to
a kernel, and the kernels run in sequence: the first writes the rows that pass
into a selection array, and each later one reads that array and overwrites it
with the shorter list of rows that still pass. By the third kernel the loop is
visiting 2% of the rows rather than all of them, which is where most of the
win on Q6 comes from.

Narrowing in place is safe because of how the kernels are written. Reading
position `i` of the selection, a kernel has written at most `i` survivors, so
the write cursor never passes the read cursor. One array per filter does the
whole chain, with no second buffer and no copying between stages.

The compiler refuses what it has no kernel for rather than guessing. A
comparison between two columns, an `=` on a double, a `NULL` literal: each
raises `UnsupportedOperationException` at plan time rather than part-way
through a scan, and the filter then runs that conjunct row by row (see the last
section). The one case worth calling out is a fractional literal against an int
column. `linenumber < 2.5` is a legitimate query, and truncating 2.5 to 2 would
silently drop every row where `linenumber = 2`. It gets no kernel instead.

## The vectorized sum folds in the same order as the row engine

Floating-point addition is not associative, so a vectorized sum that
accumulated per batch and combined at the end would disagree with the row
engine in the last few bits. The benchmark would then have to compare with a
tolerance, and a tolerance hides exactly the kind of bug worth catching.

So `RunningSum` keeps one running total across every batch, in row order,
which is the order the row engine uses. The loop reads that total into a local
and writes it back once at the end, so the JIT can keep it in a register
without changing the arithmetic. The two engines return the same `double`, bit
for bit, and the benchmark asserts equality rather than closeness.

`SUM(price * discount)` never materializes the product. There is no temporary
vector of products; the kernel multiplies and accumulates in one pass.

## Counting is not the same as summing

`SUM` over zero rows is `NULL` in SQL, not zero, and the two are different
answers. `RunningSum` therefore tracks a count alongside the total, so an
empty input is distinguishable from an input that genuinely sums to zero.
`COUNT(*)` reads `selectedCount()`, which is the length of the selection when
one is set and the row count when it is not.

## Group keys are copied out of the batch, not pointed at

Batches are recycled, so a group's key cannot be a reference into the batch it
arrived in: by the next batch those bytes are something else. Each key column
therefore keeps its own copy, one entry per group, appended the first time a
group is seen. Strings go into a private byte pool with offsets, the same
layout `StringVector` uses, so a key comparison is a byte-range compare and no
`String` is ever decoded on the grouping path.

The table itself is open addressing with linear probing: a bucket array holding
a group ordinal plus one, so zero means empty, and a parallel array of each
group's hash. Comparing the stored hash before the key means a probe that
collides in the bucket array usually costs one `int` compare rather than a walk
over the key columns. It grows at half full, which keeps probe chains short at
the cost of memory the aggregate already needs.

Keys are ordinals, not objects. Every aggregate is then a plain array indexed
by that ordinal, which is what makes folding a batch a loop over primitives.

## Doubles are refused as group keys

`GROUP BY` on a `DOUBLE` compiles to nothing and raises instead. Grouping is
equality, and equality on floating point is the wrong question to ask: 0.1 + 0.2
and 0.3 are different keys, and two values that print identically can land in
different groups. SQL engines do allow it, and this one may later, but refusing
it is better than silently producing groups a reader cannot explain. Integers,
dates and strings cover every TPC-H `GROUP BY`.

## NULL is a group, and an empty input is no rows at all

A NULL key is its own group rather than a dropped row, which is what SQL does
and the opposite of what a filter does with NULL. The store records a per-group
null flag alongside the value, so a NULL key and a zero-length string stay
distinct.

An ungrouped aggregate over an empty input returns one row of NULLs; a grouped
aggregate over an empty input returns **no rows at all**. Both are tested,
because the two operators disagreeing here would be easy to get wrong and
invisible until a query returned a phantom row.

## Grouped results come out in batches

The operator drains its child, then emits groups a batch at a time rather than
one batch however large. A `GROUP BY` on a high-cardinality column can produce
millions of groups, and materializing them in a single batch would undo the
point of a batch-at-a-time engine. Emission size is a constructor argument, and
the tests run the same query at 7 and at 1024 to prove the chunking changes
nothing.

## There is no grouped speedup number, on purpose

`RowAggregate` is ungrouped only, so there is no row-at-a-time grouped
aggregate to measure against. A timing for the vectorized version alone would
be a throughput figure with nothing to compare it to, which is not a speedup
and would be quoted as one. The number arrives when a row-side grouped
aggregate does.

## An arithmetic expression is a tree of kernels, each writing a whole vector

`l_extendedprice * (1 - l_discount) * (1 + l_tax)` compiles to a small tree.
Each node writes its values for the whole batch into a `double[]`, and a
binary node evaluates its left child into the output buffer, its right child
into a scratch buffer it owns, then combines them in one loop over primitives.
The scratch buffers are allocated once per node and reused for every batch, so
a query that runs a thousand times allocates them once.

The alternative was fusing specific shapes, recognising `a * (1 - b)` and
emitting a hand-written kernel for it. That is faster for the shapes it knows
and useless for everything else, and TPC-H alone would need a dozen such
special cases. A general tree costs one pass over a temporary array per
operator and handles any expression.

Replacing the hand-written `SUM(a)` and `SUM(a * b)` folders with this did not
change a single digit of Q6's output: the kernel multiplies and sums in the
same order the hand-written one did, which is the same order the row engine
uses. That the number did not move is the evidence the change was safe.

## Validity travels beside the values, and is skipped when it can be

A node returns a boolean saying "every row I produced is valid", and only
fills the validity array when that is false. A column with no nulls returns
true without touching the mask, and a tree of such columns never writes
validity at all. When one side of an operator has nulls and the other does
not, the valid side's mask is never even read.

This matters because `lineitem` has no nulls, so the whole Q1 expression tree
takes the cheap path, while the null handling stays correct and tested rather
than absent.

## Integer arithmetic is refused, not widened

Every node in a compiled expression must type as `DOUBLE`. An integer
subexpression is rejected instead of being evaluated in floating point, even
though doubles represent every int exactly up to 2^53. The reason is that
integer arithmetic has different semantics the moment it overflows or divides,
and silently computing it in another type is the kind of thing that produces a
plausible wrong answer. Integer kernels can be added when a query needs them;
until then such an expression runs row by row with the row engine's integer
rules.

## The row engine got a GROUP BY so the vector one could be measured

`RowGroupedAggregate` exists to be the baseline, not because anything needs a
slow `GROUP BY`. It is the textbook Volcano shape on purpose: a boxed
`List<Object>` key per row into a `LinkedHashMap`, values through the same
interpreter and accumulators the ungrouped row aggregate uses. Both row
engines share it, exactly as they share `RowAggregate`, so the only thing that
differs between `ROW_TUNED` and `VECTOR` is still the execution model.

Writing a deliberately slower operator is worth it because the alternative was
reporting a vectorized `GROUP BY` timing with nothing to compare it against,
which is a throughput figure that reads like a speedup.

## ORDER BY follows DuckDB, checked rather than assumed

Before writing the sort, DuckDB was asked how it orders things, and two of
its answers differ from what a straightforward implementation would do.

- **NULLs sort last in both directions.** DuckDB's `default_null_order` is
  `NULLS_LAST`, so a `DESC` sort still puts NULLs at the end. Postgres puts
  them first for `DESC`, which is the behaviour most people would guess.
- **Strings sort by code point, and `String.compareTo` does not.** DuckDB
  orders the fullwidth tilde U+FF5E before the emoji U+1F600. Java's
  `compareTo` compares UTF-16 code units, sees the emoji's high surrogate
  0xD83D, and puts the emoji first. A sort built on `compareTo` would silently
  disagree with DuckDB on any text outside the basic multilingual plane. The
  row engine compares code points; the vector engine compares unsigned UTF-8
  bytes, which is the same order.
- `NaN` sorts above every other double, which `Double.compare` already does.
  But `-0.0` and `0.0` are equal in SQL and `Double.compare` calls `-0.0`
  smaller, so doubles get their own comparison too.

`SortSemanticsOracleTest` pins all of this to DuckDB: a table of NULLs,
infinities, `NaN`, both zeros, supplementary characters, pre-1970 dates and
deliberate ties, sorted every way on all three systems and compared row for
row. The test was mutation-checked: swapping in `compareTo` fails it on
exactly the string orderings, and putting NULLs first fails every case.

## The vector sort sorts row numbers, not rows

`VectorSort` copies each column into a growable primitive buffer, sorts an
`int[]` permutation of row numbers, then gathers every column through that
permutation. Rows are never moved during the sort; only four-byte ints are.

The permutation is sorted with a merge sort written for `int[]`, because the
JDK's `Arrays.sort(int[])` takes no comparator and the version that does
needs `Integer[]`. Boxing every row number would allocate an object per row,
which is the cost the vector engine exists to remove. The merge sort is
stable and is checked against the JDK's own stable sort on 2,000 inputs full
of ties.

Stability is not something SQL promises, but it means two engines given the
same input in the same order break ties identically, so their outputs can be
compared exactly instead of as multisets.

Strings are compared straight out of a byte pool, so sorting never decodes a
`String`.

## Sorting is blocking and fully in memory

A sort cannot emit its first row until it has seen its last, so both sort
operators buffer their entire input. There is no spill to disk; the input
must fit in the heap. That is fine for an in-memory engine at these scale
factors and is the first thing that would break at larger ones.

The row sort copies each row into its own array because the operator below
it reuses a single cursor. It keeps a `DATE` as its integer day rather than a
`LocalDate`, so an operator above it can still call `getInt` on it.

## TopN keeps n rows instead of sorting them all

`ORDER BY ... LIMIT n` needs only the best n rows. A limit directly above a
sort becomes one TopN operator, which keeps n rows in a heap with the worst
kept row on top. A new row must beat that one row or it is dropped. If the
limit is larger than the input, the heap never fills and TopN is just a sort.

- **The row engine compares before copying.** A losing row costs one comparison
  on its sort keys and allocates nothing for primitive keys.
- **The vector engine compares a column at a time.** Each batch's first key is
  compared with the worst kept row in one loop, and later keys look only at the
  rows still winning or tied. Only winners are copied out of the batch.
- **Replaced rows are left in place.** String bytes are packed end to end, so a
  slot cannot be overwritten. Dead rows stay until they outnumber both n and
  4,096, then the live ones are copied to fresh buffers. At most about 2n rows
  are held, plus 4,096 and one batch, even when every row wins.
- **Ties go to the row that arrived first**, so TopN returns exactly what a
  stable sort and a limit would. Compaction keeps arrival order for this reason.

`TopNTest` checks that equality on 200 random orders full of ties, at limits
from zero to past the end, and `SortSemanticsOracleTest` checks limits against
DuckDB. Both sorts and both TopNs share one key comparison per engine.

Only a limit directly on a sort is combined. With a projection in between, the
full sort still runs.

## The join reuses the GROUP BY table, and undoes one of its rules

A hash join's build side is a table from key to rows, and `GroupKeys` already
maps keys to dense ordinals with every key type, NULL flags and string pools
handled. The join reuses it and adds three arrays: the first and last build
row for each ordinal, and a `next` link per build row.

Two changes made that possible. The key stores used to read a column fixed
when they were built; they now read whichever column they are handed, so the
probe side can look up keys that sit in different positions. And the table
gained `find`, a lookup that never inserts, because probing must not add the
probe's keys to the build table.

The rule it undoes is NULL. In a `GROUP BY`, NULL is a key like any other and
all the NULLs form one group. In a join, NULL equals nothing, not even another
NULL. DuckDB confirms it: joining `(1), (NULL)` to `(1), (NULL)` gives one row.
So both sides skip any row with a NULL in its key before touching the table.
Reusing the grouping table without that step would have joined every NULL to
every other NULL. `JoinSemanticsOracleTest` was mutation-checked for exactly
this: removing the skip on either engine fails three of its five tests.

## Build rows chain in arrival order

Each key's build rows are linked head to tail, not pushed onto the front, so a
probe row's matches come out in the order the build side produced them. The
row join's `LinkedHashMap` of lists does the same, so the two engines emit the
same pairs in the same order and can be compared exactly instead of as
multisets. SQL promises no join order; this is for testing.

## The probe side copies only rows that match

In Q3 the lineitem probe has 324,322 rows and 3,321 of them find a match.
The vector join therefore records matching row numbers first and gathers only
those rows into the output, rather than copying probe batches and filtering
afterwards.

The row baseline gets the same courtesy. Its first version copied all sixteen
probe columns, boxed, before checking the key, which cost it time for a reason
unrelated to being row-at-a-time. It now reads the key alone and copies the
row only on a match. A baseline that loses through carelessness makes the
speedup a measurement of the carelessness.

## The smaller join input is built

A hand-built plan names which input is built and which is probed. The
`buildside` rule (below) swaps the two when the build side's estimate is
larger, so Q3 from SQL builds the 3,111 matching customers, probes them with
orders, then builds that result and probes it with lineitem.

## Every row operator reads values the same way

Q3 found a bug from an earlier session. `RowGroupedAggregate` built its keys
with `row.get()`, which turns a DATE into a `LocalDate`, while every other row
operator keeps a DATE as its integer day. Nothing noticed until Q3 grouped on a
date and then sorted on it, and the sort's `getInt` hit a `LocalDate`. Three
operators had each written their own typed read and one got it wrong, so they
now share a single `RowValues.read`, with a test that sorts on a grouped date.

## One logical plan, three physical engines

A query is written once, as a `Plan`: scan, filter, project, aggregation,
sort, limit and join nodes that say what to compute and nothing about how.
The `Engine` turns a plan plus an `ExecConfig` into row or vector operators.
Before this existed every test wired its own operators, once per engine, and
nothing guaranteed the three wirings described the same query. Now they
cannot differ: the only thing that changes between engines is the planner's
choice of operator, which is the one variable the benchmark is about.

`Plan` is a sealed interface, so the planner's `switch` over node types is
checked by the compiler. Adding a node without teaching both engines to run
it does not compile. Each node also computes its output schema, so an unknown
column or a non-boolean filter fails while the plan is built, not halfway
through running it.

## Batch size belongs to the config, not the table

A table used to be cut into batches once, at load time, and every test that
wanted another batch size reloaded the file. Now `ExecConfig` names the batch
size, and the engine recuts the table to match, once per size, and caches the
result. The recut is a real copy into dense batches, so a batch size of 7 is
genuinely seven-row batches all the way through, not a window onto a 1024-row
batch. Operators that produce new batches (aggregation, sort, join) emit at
the configured size too.

The copy happens once per table and size, outside any timed loop that reuses
the engine, so benchmarks at the table's own batch size pay nothing.

## A projected column keeps its row position

`VectorProject` passes a column through by handing on the same vector, with no
copy. A computed column is written back to each row's original position rather
than packed to the front, so the output batch can keep the input's selection
vector unchanged. Packing would have meant copying every passed-through column
to match, which is the cost selection vectors exist to avoid.

Double expressions compile to kernels; any other computed column is evaluated
row by row. Aggregates also have kernels for integer `CASE` expressions.

A scan that names columns is planned as a scan followed by a projection. The
in-memory table holds every column anyway, so this saves nothing yet; it is
the hook where a columnar file format will read only the named columns.

## Picking columns copies nothing, on either engine

A projection that only picks columns, which is what a scan naming its columns
becomes, has nothing to compute. The vector engine already hands the same
vectors on. The row engine first routed it through `RowProject`, which runs
each picked value through the expression interpreter and boxes it into a fresh
row object, once per row. That would have charged `ROW_TUNED` for work that
has nothing to do with being row-at-a-time, the same trap as the row join that
once copied every probe row before checking its key.

`RowSelect` is a view instead: the row it hands on is the input row with its
column numbers remapped, so a typed getter on it is one array lookup and one
call. The planner uses it for any projection made only of column references,
and keeps `RowProject` for real expressions.

## A table knows whether it is already cut to a size

The engine skips recutting a table that is already in the requested shape.
"In shape" means every batch holds exactly that many rows, except the last,
which may hold fewer. A table assembled from uneven batches reports no size at
all, so the engine always recuts it; checking only the first batch would have
let such a table through and quietly ignored the configured batch size.

## The equivalence matrix

Every query in `EquivalenceMatrixTest` carries its SQL for DuckDB and a plan
for the engine, and runs on all three engines at the nine batch sizes the PRD
lists. Each runs three ways: from memory, from a colfile, and from a colfile
with zone maps off. That is 1,701 cells, and each one is compared with the
oracle, not merely with the other engines. Agreement among engines would miss
a bug they share. The colfiles use 3,001-row groups, a size no batch size
divides, so batches keep running into the end of a group.

Fifteen of the twenty-one queries run over synthetic tables of up to 70,000 rows
with NULLs in every column but the ids, strings that include accents and emoji, and
duplicate join keys. The tables are loaded in batches of 997, a size no
configuration uses, so every cell runs on a freshly recut table rather than
the shape it was loaded in.

## Comparisons follow the same order as sorting

DuckDB orders doubles with NaN above every other value and equal to itself,
and with -0.0 equal to 0.0. That rule was written for `ORDER BY` and then not
used for comparisons, and each engine got comparisons wrong in its own way.
The vector kernels used Java's operators, under which NaN fails every
comparison, so a vector filter dropped NaN rows DuckDB keeps. The row engine
used `Double.compare`, which calls -0.0 smaller than 0.0. A kernel test had
even pinned the Java behaviour as correct, without asking the oracle.

Both now use one rule, `Ordering.compareDoubles`, which moved out of the sort
package into `types` so every layer can reach it. The vector `>=` is written
`!(v < c)` and `>` as `!(v <= c)`: for any constant that is not NaN those are
exact under DuckDB's order and remain branch-free loops. A NaN constant has no
vector kernel and runs row by row.
`ComparisonSemanticsOracleTest` checks every operator against every awkward
constant on all three engines, and was mutation-checked against both old bugs.

## NOT compiles by flipping the comparison

The vector filter has no boolean vectors, so `NOT (x < c)` compiles to
`x >= c`. That is only correct because comparisons are a total order now; with
Java's NaN rules the flip would have kept rows `NOT` should drop. Double
negation unwraps, `NOT (x IS NULL)` becomes `IS NOT NULL`, and `NOT` over `AND`
or `OR` gets no kernel rather than being rewritten, and runs row by row. `IS [NOT] NULL` reads the validity
bitmap directly. Negating the smallest integer throws, as DuckDB does, instead
of wrapping to itself.

## Each aggregate is written once and used by both operators

`COUNT(col)`, integer `SUM` and `AVG`, `MIN` and `MAX` live in one place, as
grouped folders. The ungrouped aggregate runs them as a single group. Double
`SUM` and `AVG` keep their own path, a running total held in a register,
because Q6's measured speed depends on it and a per-group array would put a
store in that loop.

Integer sums fail only when the final total does not fit in a `long`.
`LongTotals` adds with wraparound and counts the wraps, so a sum that leaves
the range and comes back is still exact. Failing at the first overflow would
make the outcome depend on row order, and so on how threads split the rows.
DuckDB sums integers into a 128-bit type, so it is right where this engine
fails; returning a wrapped negative number would be worse than failing. `MIN` and `MAX` use the same order as sorting, which
matters for NaN and for strings outside the basic multilingual plane. The
vector engine has no string `MIN` or `MAX` kernel; those fold row by row with
the row engine's accumulators.

## The hash table is tested by forcing every key to collide

`GroupKeys` takes its hash mixer as a constructor argument, used only by
tests. With the mixer forced to a constant, every key lands in one probe
chain, which proves groups are separated by comparing keys, never by trusting
hashes. Planting exactly that mistake fails all four of the table's tests,
including one with two real strings that share a hash.

## How close "close" is

Both engines sum doubles left to right. Over two million TPC-H-like prices
that lands within 1.8e-15 of the exact sum, against 2.9e-17 for Kahan
summation; over values mixing magnitudes from 1e-3 to 1e12 and both signs, the
plain sum is off by 8.5e-14. The result comparator's tolerance is 1e-9, so
the plain sum sits five to six orders of magnitude inside it.

## The colfile checksums every chunk, which the PRD's footer did not list

The format is the PRD's: `CQF2` magic at both ends, row groups of 131,072 rows
by default, one contiguous chunk per column per row group, and a footer with
each chunk's offset, stored length, encoding, codec, decoded length, null
count, NaN flag and min/max. One
addition: a CRC32C per chunk and one over the footer. The gate says a flipped
byte inside a chunk must be detected, and nothing structural notices a flipped
value byte; without a checksum it would read back as a plausible wrong number.
The test flips every byte of a small file, one at a time, and every flip is
reported. CRC32C is in the JDK, so it costs no dependency.

- **Little-endian everywhere**, chunk values and footer alike, so decoding is a
  bulk `asIntBuffer().get(...)` into the vector's own array.
- **Null slots hold zero.** The bitmap is written only when a chunk has NULLs,
  and the value under a NULL is zeroed, so a file never carries whatever stale
  bytes a recycled vector held.
- **A string chunk is offsets then bytes**, and the reader hands both arrays
  to the vector without copying. Offsets that go backwards or do not cover the
  chunk are rejected rather than trusted.
- **Zone maps skip NULLs and NaN.** NaN is tracked as a separate flag because
  it is greater than everything in this engine's order and would make every
  max useless. Strings compare by code point, as sorting does.
- **The reader reads by position**, one chunk's byte range at a time, and
  counts the bytes, so projection pushdown is measured rather than assumed:
  reading 2 of 16 columns reads exactly those chunks.
- **Version 1 files are refused by name.** `CQF1` had no codec or decoded
  length in its footer; reading one says to write the file again, rather than
  misreading the footer.

## Each chunk tries every encoding and keeps the smallest

The writer encodes each chunk as PLAIN, DICTIONARY and RLE where they apply
and keeps whichever is smallest, PLAIN on a tie. Trying them all costs write
time, but the file is written once and read many times, and it makes the
fallback automatic: a chunk too varied for a dictionary or too jumbled for
runs simply loses to PLAIN. Both give up early instead of finishing a losing
attempt: a dictionary past 65,536 entries or half the rows, RLE past half the
rows in runs.

- **Dictionary codes are one byte up to 256 entries, two bytes up to 65,536.**
  Bit-packing to the exact width is a P2 item; byte widths keep decoding a
  plain loop.
- **Dictionaries apply to DOUBLE too**, keyed by raw bits so NaN and -0.0 come
  back exactly. The PRD names strings and integers, but TPC-H's discount and
  tax columns are doubles with about ten distinct values, which is a
  dictionary's best case: 8x smaller.
- **Both decode as a gather.** The dictionary, or the value of each run, is
  itself a PLAIN-encoded vector; a dictionary chunk's codes, or an RLE chunk's
  run numbers, index into it. One `gather` routine expands both, so there is
  one place for a type-specific bug, not three.
- BOOLEAN stays PLAIN: a bitmap is already one bit a row.
- The test decodes every candidate, not only the one the writer picks, so a
  broken encoding cannot hide behind never winning.

## Zone maps skip a row group only when no row can match

`ZoneMaps.mayMatch` answers one question per row group: can any row make the
predicate TRUE? It works out which of TRUE, FALSE and NULL each part of the
predicate can produce, using only the chunk statistics. NOT swaps TRUE and
FALSE, AND needs TRUE on both sides, OR on either. Combining sides this way
forgets which row produced which value, so it can only say "maybe" too often,
never "no" wrongly. Anything it does not understand, such as arithmetic or
two columns, is "maybe".

A comparison of a column against a constant checks only the two ends of the
range, which is enough because each comparison only flips once as the value
grows. That holds only if the range and the evaluator use the same order:

- NaN is left out of min and max, so a chunk with NaN treats NaN as its max,
  the top of DuckDB's order.
- -0.0 and 0.0 compare equal in both.
- An `INT64` against a double constant is converted to double in both, which
  can merge neighbours but never reorders them.
- Strings: min and max are by code point, but the row evaluator used Java's
  `compareTo`, which is UTF-16 order and puts an emoji before `～`. A group
  holding only emoji would be skipped for `s < '～'` while the evaluator said
  it matched. DuckDB agrees with code point order, so the evaluator was the
  bug. It now calls `Ordering.compareValues`, the same function the pruner
  uses, so the two cannot drift apart again.

`ZoneMapTest` runs 10,000 random predicates (nested NOT, AND, OR, IS NULL,
NULL constants, mixed numeric types) over 24 row groups built to include
constant, narrow, wide, all-NULL, one-NULL, NaN and emoji groups. It fails if
any skipped group holds a matching row, and it requires that pruning actually
skips groups. Eleven deliberately unsound changes to the pruner and evaluator
were each caught.

## A colfile scan prunes only by the filter directly above it

`Plan.scan` takes an open file as well as a table: anything implementing
`RowGroupFile`, which both `ColFileReader` and `ParquetReader` do. The scan decodes
one row group at a time and copies slices of it into one reused batch of the
configured size. Operators that keep rows already copied them, so reuse is
safe. A batch never spans two groups, so some batches are short.

When a filter sits directly on the scan, its predicate also goes to
`ZoneMaps`, and the filter still checks every row. With anything in between it
does not prune: below a `LIMIT`, skipping a group would change which rows the
limit counts. `ExecConfig.zoneMaps(false)` turns pruning off.

The row engines read through the same scan, and `RowScan` and `BoxedRowScan`
kept their loops, so the measured in-memory baselines still stand. The file
stays open across queries; whoever opened it closes it.

## CASE, IN and LIKE

DuckDB was asked first, and its answers set the rules:

- **LIKE has no escape character.** A backslash in a pattern is a literal
  backslash, so `'a%' LIKE 'a\%'` is false. Postgres would treat it as an
  escape.
- **`_` matches one character, not one byte.** An emoji is one `_`.
- **A miss against a list holding NULL is NULL.** `2 IN (1, NULL)` is NULL,
  so `NOT IN` with a NULL in the list never passes a row.
- **A NULL `WHEN` falls through to the next branch**, like FALSE.

The row engines evaluate the three new nodes directly; `NOT IN` and `NOT LIKE`
are `NOT` over them, so three-valued logic needs nothing new.

The vector filter compiles `IN`, `LIKE`, string `<>` and int or date column
pairs into kernels. A NULL row never passes, negated or not. LIKE matches on
the UTF-8 bytes, with `_` taking a whole character from its lead byte. A
pattern that is a literal followed by `%` becomes a starts-with check.

**Vector CASE splits the rows instead of computing every branch.** Each `WHEN`
runs as a filter over the rows no earlier `WHEN` claimed. Its value is
computed only for the rows it claims and written back to their positions, and
`ELSE` takes the rest. A branch never computes a row it does not own.

**Q12's `x = a OR x = b` is planned as `x IN (a, b)`**, because the vector
filter has no `OR`. The two are equal under three-valued logic, and the oracle
still runs the query as TPC-H writes it.

`CaseInLikeOracleTest` checks 5,000 random LIKEs against DuckDB on both
matchers, a third of them built from their own text so that many match. That
test found a bug: Java's regex `$` matches before a trailing newline, so the
pattern `%` + newline was taken for a plain prefix. Q12 and Q14 match DuckDB on
every engine at SF0.1 and SF1.

## Known divergences from the oracle

- `SUM` over an integer column returns `INT64` here and `HUGEINT` in DuckDB.
  The two agree for every sum that fits in a long; past that DuckDB is correct
  and this overflows. TPC-H sums are over `DOUBLE` columns, so the benchmark
  never reaches the gap.
- An integer `SUM` past the 64-bit range fails here; DuckDB returns the right
  128-bit answer.
- Not a divergence, but a trap for tests: within one query DuckDB merges
  expressions that differ only in a zero's sign, so `x / 0.0` and
  `x / -0.0` side by side both come back with one sign. And `-0.0` in SQL is a
  negated DECIMAL zero, which has no sign. The division test writes
  `'-0.0'::DOUBLE` and runs each division as its own query.
- Join keys must have the same type on both sides. DuckDB would cast an
  `INTEGER` key to `BIGINT` to join them; this refuses the plan instead.
- TPC-H's money columns are cast to `DOUBLE` at generation time for most
  tests, so both sides read identical data. Double addition is not
  associative, so those sums depend on evaluation order, which is why
  comparison uses a relative tolerance. A `DECIMAL` result is compared exactly.
- `DECIMAL` is always 18 digits, so a product or sum past 64 bits fails here,
  where DuckDB widens to 128 bits. `CAST(... AS DECIMAL)` is not parsed, and a
  decimal literal with an exponent or more than 18 digits is a `DOUBLE`.

## SQL is parsed by hand, and the binder plans the joins

- **The lexer counts columns in code points**, so an error after an emoji still
  points at the right place. Every token keeps its line and column, and every
  `SqlException` message starts with them.
- **Precedence is one method per level**: `OR`, then `AND`, then `NOT`, then a
  single comparison or `IS`/`BETWEEN`/`IN`/`LIKE`, then `+ -`, then `* /`, then
  unary minus. Comparisons do not chain, so `a = b = c` is an error rather than
  a silent `(a = b) = c`.
- **`BETWEEN` parses its bounds one level below comparison.** Its bounds are
  arithmetic expressions, so the parser never sees the `AND` inside
  `x BETWEEN 1 AND 2 AND y` as a boolean `AND`.
- **Nesting stops at depth 512.** A recursive descent parser turns ten thousand
  `(` into a `StackOverflowError`; the PRD wants only `SqlException` out of the
  parser, so the fuzzers include that input.
- **`-9223372036854775808` is special-cased**, because its digits alone overflow
  a long before the minus sign is applied.
- **Joins are planned from the `WHERE` clause.** `WHERE` and every `ON` are split
  into `AND` conjuncts. A column-equals-column conjunct between a
  joined table and the next one becomes a hash-join key when both sides have
  the same hashable type; a `DOUBLE` equality stays a filter, since hashing
  doubles has the same problem as grouping by them. Tables join left-deep
  in `FROM` order, each new table as the build side, and whatever is left
  filters the joined rows; the optimizer then pushes each conjunct down. There
  are no cross joins, so a table with no
  equality linking it in is an error.
- **Join keys must have the same type.** DuckDB would cast an `INTEGER` key to
  `BIGINT`; the hash table compares raw values, so a mixed-width equality is
  only a filter. If it is the only link to a table, the binder refuses.
- **Colliding column names become `alias.column`** inside the plan, which is
  what makes a self-join work.
- **`x = a OR x = b` becomes `x IN (a, b)`**, which DuckDB also does. It is the
  same under three-valued logic, and the vector filter has `IN` but no `OR`.
- **A string compared with a `DATE` is a date**, matching DuckDB's implicit
  cast, so `t_d BETWEEN '1994-09-01' AND '1994-10-01'` works.
- **An `IN` list with a non-constant becomes an `OR` of equalities.**
  `x IN (a, b)` and `x = a OR x = b` agree under three-valued logic, `NULL`s
  included, so the constant-only `IN` node stays simple.
- **An untyped `NULL` takes the type of the expression next to it**: the other
  side of an operator, the other branches of a `CASE`, the input of `IN`.
- **`GROUP BY` accepts an expression, a position, or a select alias, but a real
  column wins over an alias of the same name.** DuckDB confirmed that order:
  `SELECT CASE ... END AS t_k ... GROUP BY t_k` groups by the column.
- **The select list is projected under internal names** (`#0`, `#1`, ...), so
  `ORDER BY` can add hidden columns and two outputs can share a display name.
  A last projection drops the hidden columns and applies the display names.
- **`CAST` only folds constants.** `CAST('1998-09-02' AS DATE)` is how DuckDB's
  TPC-H text writes dates; there is no cast operator in the engine.
- **Every engine must match DuckDB on every SQL query.** The vector engine
  covers expressions it has no kernel for by running them row by row (next
  section). It still refuses `DOUBLE` group keys; the SQL prompt reruns such a
  query on `rowtuned` and says so.

## Expressions without a kernel run row by row, inside the vector plan

The kernels cover what TPC-H needs, and SQL reaches far past that: a column
compared with an expression, mixed integer widths, `OR`, `MIN` of a string. The
vector engine used to refuse those plans. Now each place that compiles kernels
falls back to the row engine's own evaluator for the piece it cannot compile,
and only that piece.

- **Filters fall back per conjunct.** A conjunct with no kernel becomes a
  predicate that walks the current selection, evaluates each row, and keeps the
  rows that are TRUE. Those predicates run after every kernel in the chain, so
  the cheap kernels shrink the selection first and the slow path sees fewer
  rows.
- **Projections fall back per column.** A computed column that is not a
  `DOUBLE` with a kernel is evaluated for each selected row and written to a
  vector of its own type, at the row's physical position. Unselected rows are
  `NULL`; the batch keeps its selection, so nothing reads them.
- **Aggregates fall back per aggregate.** A `GroupFolder` with no kernel keeps
  one of the row engine's `Accumulator`s per group, so string `MIN` folds with
  exactly the code-point order the row engine uses.
- **The semantics cannot drift**, because the fallback is the same
  `RowEvaluator` and the same accumulators the row engines run. The cost is a
  boxed value per row for that expression, which is what the row engine pays
  everywhere.
- **TPC-H does not touch it.** Every TPC-H plan still compiles fully to kernels,
  and Q12 measured 5.4 ms before and after the change in back-to-back runs.
- `PredicateCompiler.supports` still reports whether a predicate has kernels
  all the way down, so the kernel tests keep checking coverage, not just
  answers.

## Random SQL is checked against DuckDB

`SqlGenerator` writes well-typed random queries over the two test tables, and
`RandomSqlTest` runs each one on every engine at batch sizes 7 and 1024 against
DuckDB: 1,000 seeds per build, and `-Dsql.fuzz=20000` for a longer hunt. The
first runs found three real gaps, all in the binder: `IN` lists with columns,
`DOUBLE` equalities chosen as join keys, and a missing `BOOLEAN` group key.

- **Expressions are typed by construction.** Each node asks for a kind (int,
  double, string, date, boolean) and builds arithmetic, `CASE`, comparisons,
  `BETWEEN`, `IN`, `LIKE`, `IS NULL`, `AND`, `OR` and `NOT` that produce it, so
  almost every query binds and the failures that remain are real.
- **Decimal literals include ones binary cannot hold**, such as `1.1` and
  `0.07`. Both engines parse them as `DECIMAL` and do exact math, so
  `t_k * 1.1 = 3.3` is true in both. Parsing them as doubles again fails 77 of
  1,000 queries.
- **Division is only by nonzero constants**, and integer multiplication only by
  small ones, so nothing overflows or divides by zero.
- **Joins always link `t_n = u_n`.** Joining on the strings alone would produce
  about 240,000 rows per query, slow without finding anything new.
- **`ORDER BY ... LIMIT` always ends with the row ids**, so ties cannot make two
  correct engines disagree on which rows survive the limit.
- **Predicates start from a column.** The first version compared constants with
  constants half the time and a quarter of its queries returned no rows; with a
  column on the left, 82% of queries return rows.
- A failure message prints the seed and the SQL, so any divergence can be
  replayed alone. Six planted bugs were each caught by the default 1,000 seeds
  plus the hand-written suite.

## The optimizer is five rules, each one switchable

The binder produces a plan that is correct but naive: every scan reads every
column, and every condition that is not a join key sits in one filter above
the joins. `Optimizer` rewrites it with five rules, in this order:

- **`fold`** evaluates every expression with no column in it, using the row
  evaluator on an empty row, so a folded constant is exactly what the engines
  would compute. `1/0` folds to `Infinity`, as at run time. An expression that
  throws, such as negating `Long.MIN_VALUE`, stays unfolded and fails only if a
  row reaches it. `x AND FALSE` becomes `FALSE` and `x OR TRUE` becomes `TRUE`,
  which three-valued logic allows even when `x` is `NULL`.
- **A filter that folds to `FALSE` or `NULL` becomes an empty table** with the
  same schema, so nothing below it runs: `WHERE 1 = 0` over a colfile reads
  zero bytes, which a test asserts. A `TRUE` filter disappears.
- **`pushdown`** splits filters into conjuncts and moves each one as low as it
  can go. It rewrites a conjunct through a projection by substituting the
  projected expressions, and sends it to whichever join input has all its
  columns. A filter directly on a colfile scan also prunes row groups by zone
  map, so pushdown is what feeds the zone maps.
- **Pushdown stops where moving a filter changes the answer.** It never passes
  a `LIMIT`, which counts rows. It passes an aggregate only when the conjunct
  reads group keys alone; one on an aggregate's output stays above. Nothing
  passes an ungrouped aggregate, which yields one row even from no input. A
  left join's padded side is protected, as its own section explains.
- **`buildside`** estimates both join inputs and swaps them when the build side
  looks bigger. A projection restores the original column order, so nothing
  above the join notices.
- **Estimates are row counts from metadata times fixed guesses**: an equality
  keeps a tenth, a range a third, `LIKE` a quarter. An aggregate keeps a tenth
  and a join keeps its larger input. They are rough, and only used to compare
  the two inputs of a join and to print in `EXPLAIN`.
- **`prune`** walks the plan from the top, carrying the columns the parent
  reads. Filters, sort keys, group keys and join keys add theirs, so a column
  used only by `ORDER BY`, `GROUP BY` or `WHERE` is still read. Unused
  projections and aggregates go. A scan keeps one column even when nothing
  reads it, because `count(*)` still needs the row count.
- **Every rule is off-able** through `ExecConfig.rule(name, false)` or `.rule`
  in the prompt. `SqlOracleTest`, `RandomSqlTest` and the equivalence matrix run
  every query with all rules on, all off, and each one off alone; all must
  match DuckDB. Ten seeded bugs, one or more per rule, were each caught; the
  one that first survived, a `NULL` filter keeping every row, added the
  constant-predicate queries to `SqlEdgeQueries`.
- **`EXPLAIN` prints the optimized plan with estimated rows**, and
  `ExplainGoldenTest` compares eleven plans against files in
  `src/test/resources/explain`. `-Dexplain.update=true` rewrites them, and the
  diff is then the review.

## The Parquet reader is hand-written, and refuses what it cannot read

The PRD rules out parquet-mr, so `storage/parquet` reads the format from the
spec. Its only dependency is snappy-java.

- **Thrift is decoded into a generic map**, field id to value, not into
  generated classes. Skipping an unknown field then needs no schema: every
  value is read by its wire type and kept or dropped. Nesting is capped at 64
  and varints at 10 bytes, so a corrupt footer fails instead of recursing or
  looping.
- **What it reads:** flat `REQUIRED` and `OPTIONAL` columns of `BOOLEAN`,
  `INT32` (plain, date, and signed or narrow unsigned integers), `INT64`
  (plain, or a `DECIMAL` of up to 18 digits), `FLOAT`, `DOUBLE` and string
  `BYTE_ARRAY`; PLAIN, dictionary and RLE boolean
  encodings, including a fallback from dictionary to PLAIN partway through a
  chunk; data pages v1 and v2; no compression, Snappy or gzip.
- **Everything else is an error that names it**, as `unsupported: X`: nested
  or repeated columns, `DECIMAL` stored as `INT32` or fixed-length bytes,
  timestamps, unsigned 32- and 64-bit
  integers, ZSTD and other codecs, delta encodings, encrypted footers, and
  chunks stored in another file. A wrong answer is worse than no answer.
- **Both file formats sit behind one interface**, `RowGroupFile`: schema, row
  groups, per-chunk statistics and a read of chosen columns. Scans, zone maps,
  column pruning, the estimator and `EXPLAIN` needed no Parquet-specific code.
- **Strings are appended in row order**, so a NULL string is a gap that is
  padded with an empty, NULL-marked value before the next real one.
- **Correctness is checked against two writers.** Every row of every SF0.1
  TPC-H table DuckDB writes must match DuckDB reading the same file. Four
  pyarrow files committed under `src/test/resources/parquet`, with
  `fixtures.py` to regenerate them, cover v2 pages, small pages, many row
  groups, gzip, a mid-chunk fallback, NaN and an all-NULL column. The 221 SQL
  oracle queries and the equivalence matrix also run with every table read
  from Parquet.

## Parquet statistics are trusted only where the format makes them safe

A Parquet chunk's statistics become the same zone map a colfile chunk has, and
`ZoneMaps` decides as before. A chunk whose statistics cannot be trusted has
none, and `ZoneMaps` treats a missing zone map as "any value, any nulls", so
that chunk is always read.

- **`min_value` and `max_value` are preferred.** The older `min` and `max`
  fields are used for numbers only: old writers filled them for strings by
  signed byte comparison, which puts `é` before `a`.
- **Floating chunks are always marked as possibly holding NaN.** Writers leave
  NaN out of min and max and do not say whether any was there. DuckDB 1.5.6
  gets this wrong on a pyarrow file: `WHERE f64 > 1400` returns 66 rows when
  pushed into its Parquet scan and 122 when the same predicate is evaluated
  after the scan. This reader returns 122; the fixture test compares against a
  DuckDB table copied from the file, not against DuckDB's pushed-down scan.
- **A missing null count means no zone map**, since "no nulls" cannot be
  assumed. A chunk with a null count but no bounds keeps a zone map only if
  every row is NULL.
- **A bound that is not valid UTF-8 means no zone map.** Writers may truncate
  long string bounds, and a cut can land inside a character.
- **Signed zeros need no widening.** The spec asks readers to treat a zero min
  as -0.0 and a zero max as +0.0, but `Ordering` already compares them equal.
- `ParquetStatsTest` runs 10,000 random predicates, string and NaN columns
  included, over 15 DuckDB-written row groups and fails if a skipped group
  holds a match. Breaking any of the first four rules on purpose was caught.

## Parallel queries return one thread's rows, in one thread's order

`exec/parallel` runs a plan on several workers. SQL leaves most row orders
open, but keeping the single-threaded order means every thread count can be
compared row for row, so a race shows up as a failed test and not as a
plausible reordering.

- **A morsel is the unit of work**: one row group of a file, or about 16,384
  rows of an in-memory table. Workers take the next one from an atomic counter,
  so a slow morsel delays one worker and nobody waits for a fixed share.
- **A worker runs the whole pipeline** on its morsel: scan, filter, project,
  join probe, and its own partial aggregate or sort. Each worker builds its own
  operators on its own thread. Only the morsel counter, read-only tables and
  finished join tables are shared.
- **Scans wrap shared batches.** A filter narrows a batch's selection in
  place, so each worker gets its own `VectorBatch` around the same columns.
- **Rows without a blocking operator** are copied into a slot per morsel, and
  the slots are emitted in morsel order.
- **Aggregates merge once, at the end.** Each group remembers its birth: the
  morsel it first appeared in, then its number within that worker. Merging keeps the earliest birth and
  output is sorted by it, which is the order one thread would have found them.
- **Sorts add a hidden position column** as the last key, so no two rows tie.
  Each worker sorts its own rows, and the runs are merged through a heap on
  one thread. TopN does the same with at most n rows per worker.
- **Join tables are built before the workers start**, on one thread, and only
  read afterwards. The build side's own scan may run in parallel.
- **A plain `LIMIT` over a scan runs on one thread**, because it stops after a
  few batches and workers would read far past the limit.
- **Float sums can differ in their last bits** between thread counts, since
  addition order changes. Tests allow a relative 1e-9. `MIN` and `MAX` may
  return either zero when a column holds both -0.0 and 0.0.
- **The row engines stay single-threaded** and refuse more than one thread;
  they exist as baselines.

## A failed worker stops the query, and the query waits for every worker

The first exception is kept and the morsel queue is cancelled, so the other
workers stop at their next morsel. The caller waits until all of them have
stopped and then rethrows the original exception. Returning earlier would let a
worker read a file the caller is about to close.

Workers are never interrupted. Interrupting a thread inside a `FileChannel`
read closes the channel for every other reader, so one failed query would break
the table. If the caller itself is interrupted, the query is cancelled, the
workers are still waited for, and the interrupt is passed on.

`ParallelFailureTest` injects read errors at the first, middle and last morsel,
on both sides of a join, under every parallel operator at 2, 3, 8 and 32
threads. It checks that the same exception comes out, that no read is still in
flight, and that the engine then runs the same query correctly.
`ParallelRepeatTest` runs nine queries 100 times at each of 1, 2, 3, 8 and 32
threads, from memory and from Parquet, against one thread's exact order.

## A LEFT JOIN pads misses from one all-NULL build row

- **Only the probe side is kept.** Every probe row is looked up once, so a miss
  is known the moment its chain comes back empty, and the join emits the row
  with NULLs for the build columns. Keeping the build side instead would need a
  matched flag per build row and a final pass after every probe, which in
  parallel means a barrier across workers.
- **The NULLs come from a real row.** A padded `JoinTable` appends one entry
  whose every column is NULL, and a miss gathers that row like any match. The
  gather loops stay the same, and inner joins keep a table with no NULL row,
  so they never pay for the null checks.
- **A probe row with a NULL key is a miss, not a dropped row**, which is the
  one place the left join's loop differs from the inner one's.
- **The optimizer treats the padded side as untouchable.** `buildside` never
  swaps a left join, since swapping would keep the wrong table's rows.
  `pushdown` still moves a `WHERE` conjunct on the kept side below the join,
  but one on the padded side stays above it: `WHERE u_id IS NULL` keeps the
  misses above the join, and would keep nothing if it filtered `u` first.
- **The binder keeps an `ON` clause with its join.** For an inner join, `ON` and
  `WHERE` mean the same thing, so both feed one pool of conjuncts. For a left
  join they differ: a conjunct on the joined table's own columns filters that
  table before the join, so its rows become misses instead of vanishing. A
  column-equals-column conjunct between the joined table and earlier ones
  becomes a key. Anything else, such as a test on the kept table alone, would
  need a residual condition evaluated per match, so the binder refuses it with
  the conjunct's position.
- **Inner joins never reorder across a left join.** Tables before a left join
  are joined first, in whatever order the equalities allow; the left join then
  takes all of them as its probe side.
- **Every test was checked by breaking it.** Removing the pushdown guard, the
  `buildside` guard or the padding each failed between 160 and 288 cells of the
  equivalence matrix. The `buildside` guard failed nothing at first, because
  every test query already built its smaller table; a query keeping the
  smaller table was added so that it does.

## DECIMAL is a scaled long, with the scale on the field

- **The value is an unscaled `long`; the scale sits on the `Field`.** `12.34`
  in a `DECIMAL(18,2)` column is the long 1234. Storage, gathers, hashing,
  sorting and group keys treat it exactly as `INT64`, so most of the engine
  needed one more `case` label and nothing else. The colfile footer keeps the
  scale in the byte above the NULL flag, and Parquet's `DECIMAL` logical type on
  `INT64` maps straight onto it.
- **Types follow DuckDB's.** `+` and `-` keep the larger scale, `*` adds the
  scales, `/` and anything beside a `DOUBLE` become `DOUBLE`. `SUM`, `MIN` and
  `MAX` keep the scale; `AVG` is a `DOUBLE`. `0.05` is a `DECIMAL` with scale 2,
  as it is in DuckDB, rather than a double near 0.05.
- **One rewrite makes scales meet, so kernels add raw longs.** Before any
  optimizer rule, the operand with the smaller scale in every sum, comparison,
  `CASE` and `IN` list is multiplied by an exact `1.00`, with as many zeros as
  the gap. After that, `x + y` is a long addition and `x > 2.50` compares
  against the long 250. A literal is rescaled itself, so `l_quantity < 24`
  stays a column-against-constant filter on the long 2400.
- **Exact, or an error.** Overflow throws rather than wrapping. Kernels flag
  overflow with a branch-free OR over the whole batch, and only when the flag
  is set do they recompute and check the rows that are valid, because a NULL
  slot can hold any leftover value. A field with more fraction digits than its
  column's scale fails to load instead of rounding.
- **Results leave as `BigDecimal`, and tests compare them exactly.** TPC-H Q1,
  Q3, Q6, Q12, Q14 and Q13's counts, run over dbgen's own `DECIMAL(15,2)`
  columns, match DuckDB digit for digit on every engine, and at 4 threads. At
  SF0.1, Q1's `DOUBLE` `sum_charge` changes in its last digits between 1 and 8
  threads; the `DECIMAL` one is 5256751331.449234 everywhere, DuckDB's answer.
- **Every test was checked by breaking it.** Dropping the alignment pass, the
  `AVG` divisor, the result scale, a product's scale, the colfile's zone-map
  rescaling, Parquet's scale, an overflow flag or the NULL check on overflow
  each failed between 1 and 29 tests. The zone-map mutation failed nothing
  until a test column rose with the row id, since random values gave every row
  group the whole range.

## SIMD filters compare a vector of rows, then look up which ones passed

- **Only the first filter of a batch uses SIMD.** It reads its column densely,
  row 0 to n. Every later conjunct reads through the selection the first one
  left, which is a gather, and NEON has no gather instruction, so those stay
  scalar. On this machine's 128-bit NEON registers that is 4 lanes for `INT32`
  and `DATE`, and 2 for `DOUBLE`, `INT64` and `DECIMAL`.
- **The mask becomes row numbers without a branch per row.** A compare gives a
  lane mask; a 16-entry table maps each 4 bits of it to the offsets of the set
  bits. The kernel writes all four candidate rows and advances by the mask's
  bit count, so the next write covers whatever failed. The scalar loop's
  `if (v[i] >= c) out[k++] = i` mispredicts whenever the outcome is a coin
  flip, and a loop over the mask's set bits still branches once per kept row.
- **Writing past the kept rows is safe by arithmetic.** After i rows at most i
  are kept, so a write at `k + 3` stays below `i + 4`, which the loop bound
  keeps within n.
- **The Vector API is optional at run time.** It is an incubator module, so
  using it needs `--add-modules jdk.incubator.vector`. The kernels sit in one
  class that loads only if the module is there; without it, as in `./sql.sh`,
  the scalar loops run, and that class is never loaded. `-Dcolumnar.scalar=true`
  turns SIMD off under the same flags, which is how the benchmark compares the
  two. Tests and benchmarks load the module.
- **Each SIMD kernel is tested against the scalar loop it replaces**, on 3,000
  random batches per operator, with NULLs, NaN, `-0.0`, the ends of the int and
  long ranges, and lengths that leave a tail. Breaking the NULL mask, the NaN
  rule, a table entry or the tail loop each failed that test. Dropping the
  2-lane mask failed nothing, because two lanes cannot set a third bit.

## Fusing arithmetic into one loop was measured, and left out

- **Each expression node writes its own array.** `price * (1 - discount)`
  gathers `price`, fills a constant, gathers `discount`, subtracts, then
  multiplies: five passes over the batch. A fused version read the column or
  constant operand inside its parent's loop, so the same expression took two
  passes. It matched the scalar row engine on every test and failed them when
  any operand order was flipped.
- **It changed nothing measurable.** Q1, Q6, and an ungrouped
  `sum(l_extendedprice * (1 - l_discount) * (1 + l_tax))` ran within run-to-run
  noise of the unfused build at SF0.1, at one thread and at eight. A 1,024-row
  batch is 8 KB per column, so every extra pass reads and writes L1 cache.
  A standalone loop test
  did show fusion about 1.8x faster, but only with arithmetic and nothing else
  around it.
- **Q1's time is in grouping, not arithmetic.** A JFR profile of Q1 on the
  vector engine puts about 8% of samples in expression kernels, and most of the
  rest in looking up group keys (the byte compare of `l_returnflag` and
  `l_linestatus`) and in the per-group fold loops. With only four groups, each
  `sums[group] += v` waits on the previous store to the same slot.

## LZ4 trades scan time for file size, so it is off by default

- **LZ4 runs after the encoding, per chunk, and only where it saves bytes.**
  The writer picks the smallest encoding first, then compresses that chunk and
  keeps the result only if it is shorter. Dictionary and RLE chunks of dates
  and small ints are already dense, so they usually stay uncompressed; strings
  and wide numbers shrink the most.
- **The checksum covers the stored bytes**, so a damaged chunk is reported
  before it reaches the decompressor. The footer's decoded length is checked
  against what LZ4 produced, and a length more than 255 times the stored bytes,
  more than LZ4 can expand to, is refused before allocating anything.
- **The decompressor is lz4-java's pure Java one, bounds-checked.** The
  original `org.lz4` artifact's last release is a relocation to
  `at.yawk.lz4`, where it is maintained now. Its JNI build decompresses
  about 3x faster here, but it unpacks a native library at run time, and the
  reader is meant to survive a hostile file.
- **With the file in the OS cache, LZ4 makes queries slower.** Reading cached
  bytes costs almost nothing, so decompression is pure overhead: in
  `Lz4Benchmark`, Q6 and Q1 over the LZ4 file read fewer bytes and take longer.
  LZ4 pays only when the read itself is slow. If a query reads `R` decoded
  bytes, `C` stored, from storage at `B` bytes/s and decompresses at `D`, LZ4
  wins when `R/B > C/B + R/D`, that is when `B < D (1 - C/R)`. At about 0.8
  GB/s for `D` and Q6's ratio of about 0.77, that is storage slower than about
  200 MB/s: a hard disk or a network store, not this laptop's SSD.
- `ColFileWriter.DEFAULT_CODEC` is `NONE`; `Codec.LZ4` is an argument to
  `write`.

## Joins copy only the columns read above them

- **A column a filter reads is still there after the filter.** `prune` keeps
  it, because the filter needs it, and a filter passes its whole input up with
  a selection. In Q13, `o_comment` is read by `NOT LIKE` and by nothing above,
  yet the join's build side copied all 1.5 million comments at SF1 into its
  buffers. In Q12 and Q14 the join gathered date columns only a filter read.
- **`late` puts a projection on each join input that drops them.** A
  projection of plain columns shares the input's vectors, so it copies
  nothing; the join then gathers and buffers fewer columns. A join input whose
  columns are all read above, keys included, is left as it was, so most plans
  gain no node at all.
- **Late materialization here means copying a column only where it is read.**
  The scans and filters of the in-memory engine already copy nothing; they hand
  vectors up with a selection. Joins are where columns are first copied, so
  joins are where unread columns cost something.
- **Q13 is where it pays.** In `LateBenchmark` at SF1, Q13's counts ran about
  1.4x faster with the rule, on one thread and on eight. A profile after the
  change puts about 54% of samples in `LIKE` and about 4% in join copies. Q3, Q12 and Q14 change by under 6% either way,
  because the columns they drop are a few ints and dates.
- **The row engine pays for the extra node on the probe side.** Its projection
  is a view that redirects every column read, one more call per probe row.
  ROW_TUNED Q13 gets about 1.2x faster, since its build side copies less, but
  Q3 gets about 6% slower. The engines still run the same optimized plan, so the
  engine comparisons stay like for like.
- **Decoding file columns after the filter was measured, and not built.**
  Deferring a column's decode until its rows survive helps only columns read
  just for survivors. In Q6 over a colfile that is only `l_extendedprice`,
  which is stored `PLAIN`, and a JFR profile of Q6 at SF1 put 0 of 745 samples
  in decoding it. The decode time is in the dictionary columns the filter
  reads anyway.
- **Unit tests check the plans, the matrix checks the answers.**
  `LateMaterializationTest` pins which columns reach each join, including a
  join under a join and a left join's `ON` filter. Every oracle suite runs with
  `late` off as one of its variants, so each query is checked against DuckDB
  with and without it. Six planted bugs, from dropping a join key to skipping
  the build side, were each caught.
