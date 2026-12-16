# SQL execution and limits

Prepare a statement, bind parameters and read rows as a stream. Inspect
the logical plan before running a query and check the store requests it actually
made afterwards. For setup, see the [SQL overview](../README.md).

## Prepare and stream

Continue inside the `try` block in the [SQL example](../README.md#set-up),
after inserting Ada. This example uses the SQL guide's `Person(name, age)` model.
Preparation checks the statement against the catalog without reading records.
Supply values in the order the `?` markers appear. Parameter metadata starts at
position zero. You can reuse the same prepared query with different values.

Numeric context infers floating-point or exact parameters where possible. Expressions such as `ABS(?)` accept either numeric category and expose `ANY` output metadata; individual result cells carry their actual numeric type. Numeric constraints also propagate through unary arithmetic and numeric functions in compound and derived outputs. Conflicting nonnumeric constraints fail during preparation; nonnumeric parameter values are rejected before reads. Key and enum parameters retain their domain checks through `CASE`, `COALESCE`, and `NULLIF`.

```kotlin
import kotlinx.coroutines.flow.collect
import maryk.sql.SqlExecutionStatus
import maryk.sql.SqlValue

val prepared = sql.prepare(
    "SELECT name, age FROM Person WHERE age >= ? ORDER BY name LIMIT 20",
)
val plan = prepared.explainPlan()
println(plan.operators.map { it.operation })

val execution = prepared.execute(listOf(SqlValue.Int64(18)))
execution.rows.collect { row ->
    println(row["name"])
}
val summary = execution.awaitCompletion()
check(summary.status == SqlExecutionStatus.SUCCEEDED)
for (access in summary.accesses) {
    println(listOf(access.table, access.path, access.index, access.fetchedRows))
}
```

An execution's flow has one collector. Call `execute()` again to rerun it. `cancel()` before collection performs no reads. Cancellation during collection cancels its work and leaves the datastore open. Calling `awaitCompletion()` before collecting or cancelling is an execution-state error.

SQL `LIMIT` is successful completion. Stopping consumption early, for example with `take(10)`, is cancellation of an incomplete execution. Rows emitted before an error or cancellation are a partial result. Completion is published after cleanup.

`query()` collects a bounded result for convenience. Use the flow API when the caller can process rows incrementally. Sorting, grouping, joins, and duplicate elimination may still need bounded intermediate storage.

## Compare the plan with actual reads

`explainPlan()` describes logical operators such as a scan, filter and sort.
`explain()` gives a text description of the same prepared query. Neither needs
parameter values. The store chooses its actual access path when you run the query.

After collection, `summary.accesses` groups requests by table, path and index.
A `GET` looks up keys. A scan can report `TABLE_SCAN`, `INDEX_SCAN` or
`UNKNOWN_SCAN` when the store does not identify the path. The index name can be
absent. Compare `fetchedRows` with `returnedRows` to see how many records
reached the SQL layer and how many rows the caller got. For example, a filter
can return one row after a whole page of records has been fetched.

In the example above, the plan includes a scan, filter and sort with a limit.
The Memory store reports `[public.Person, TABLE_SCAN, null, 1]`. It fetched Ada
using a table scan. The null in this output means there is no index name.

In the [Data Browser](../../app/docs/README.md#sql-queries-and-writes), choose
**Explain** for the logical plan. After **Run query**, choose **Store access**
to inspect reported reads. A constant query such as `SELECT 1` needs no store access.

SQL checks scan progress and response boundaries before forwarding a page.
A stalled cursor, oversized page or unexpected key can invalidate a result even
when enough rows arrived to satisfy `LIMIT`. Discard partial rows after a failed
execution.

## Consistency and storage engines

The default `SqlConsistency.Current` reads the current store as each request runs.
Multi-request queries can observe concurrent changes across pages and joined sources.
To apply one version boundary, run the prepared query again with `Snapshot`.
The SQL setup enables `keepAllVersions` for this example.

```kotlin
import maryk.sql.SqlConsistency
import maryk.sql.SqlReadOptions

val snapshot = prepared.execute(
    parameters = listOf(SqlValue.Int64(18)),
    options = SqlReadOptions(consistency = SqlConsistency.Snapshot),
)
snapshot.rows.collect { row -> println(row["name"]) }
```

Snapshot reads require `keepAllVersions` and a store that implements `SnapshotVersionProvider`. The execution captures one exclusive version boundary for all its reads. `AtVersion(version)` requires the same support and rejects versions at or above that boundary. Both modes select committed data from retained history.

On transaction-capable stores, standalone `Snapshot` and `AtVersion` queries
also check the datastore revision on every fetch. This catches hard deletes
and imports that could change history below the cutoff. Opening the revision
and capturing the boundary each count as one store request. A custom store
that only implements `SnapshotVersionProvider` supplies the cutoff alone.

`prepared.executeAtHistoricalCutoff(version)` can also read retained versions
without a snapshot provider. In that case the store cannot confirm whether
the requested version has already been reached. Transaction-capable stores
still check that the revision stays unchanged across fetches.

Use `readSnapshot` to run a report across several queries at one revision.
It requires transaction support. The default `Current` mode works even when
the store keeps no history, including on FoundationDB.

```kotlin
import maryk.sql.readSnapshot

val report = sql.readSnapshot { view ->
    val count = view.query("SELECT COUNT(*) FROM Person")
    val names = view.query("SELECT name FROM Person ORDER BY name")
    count.rows.single()[0] to names.rows
}
```

Writers can continue while the report runs. Any intervening write, even to a
different table, can make the next fetch fail with `SqlErrorCode.CONSISTENCY`.
Discard partial output and retry the whole report from a fresh revision.
Collect prepared queries inside the block. The scope shares transaction
limits across queries and closes without writing a commit receipt. For a long
report on a busy store, consider querying an isolated restored copy.

Inside a SQL transaction, `Current` sees staged writes. `Snapshot` and `AtVersion` read committed history under the transaction's opening revision. Historical reads count toward cumulative operation, read-key, and returned-row limits. Each submitted request and response has its own payload limit. Rolling back to a savepoint restores the cumulative allowance. Commit checks the opening revision again and reports durable mutation results.

| Store | SQL execution platforms | Automatic snapshot provider |
| --- | --- | --- |
| Memory | All Memory targets | Yes, with retained versions |
| IndexedDB | JS and WasmJS | Yes, with retained versions |
| RocksDB | Its supported JVM, Android, and Native targets | Yes, with retained versions |
| FoundationDB | Its supported JVM and desktop Native targets | Not currently implemented |
| Remote | Its supported JVM and desktop Native targets | Depends on the server's store |

SQL targets the same common platforms as Maryk core. An application must also choose a datastore available on its platform. Server-side authorization and encryption continue through ordinary store requests; a local SQL catalog is not an authorization boundary. When using Remote, deploy a matching server version for request and projection behavior.

## Resource limits

`SqlOptions` provides configurable limits:

| Limit | Default |
| --- | --- |
| Store page size | 256 rows |
| Fetched rows | 100,000 |
| Result rows | 100,000 |
| Logical intermediate buffer | 16 MiB |
| Groups | 10,000 |
| Store requests | 1,000 |
| Execution timeout | 30 seconds |
| Expression work | 10,000,000 steps |

Parsing also bounds SQL text, token count, nesting, parameters, and numeric precision. Exceeding a limit fails the execution with `SqlErrorCode.LIMIT`; it never silently truncates results. A query's own deadline reports `FAILED`, while caller cancellation reports `CANCELLED`. Mutations share one time, request, expression, and buffer budget across selection and the final write; `maxResultRows` also bounds insert rows. Buffer counters estimate retained logical data, not exact platform heap allocation. Fetch counters measure returned records and requests, not physical index entries or network bytes hidden inside a storage engine. Expensive loops check cancellation cooperatively.

SQL scans accept shorter pages when the store reaches its projected byte
target. The executor follows the continuation and counts each request toward
the request budget. Point lookups use row-count batches without a continuation.
For large values over Remote, reduce `SqlOptions.pageSize` if a Get batch
exceeds the transport frame limit. A single record must fit in a frame.

The buffer limit applies to the combined live data of the execution. For example,
when a sorted row moves into the result collected by `query()`, its reservation
moves from the sort buffer to the result. A streaming collector owns the rows it
keeps outside Maryk. Temporary indexes for joins and predicates can be dropped
to make room for required data. A join then continues through the remaining
buffered candidates in order, without reading the table again.

Sorting by a selected column, alias or ordinal reuses the projected value.
The distinct index keeps references to buffered rows. A separate sort expression
can require an additional value per row. Conflict lookups in an upsert release
their resolved keys after each page. Duplicate detection spans the whole statement.

Computed grouping keys count toward the buffer limit. Grouping by a column
already retained in the input row reuses its value in incremental aggregation.
After a group is projected, its space becomes available to the next output row.
Window functions finish evaluating their frames before projection starts, then
release input rows and window values as each row is projected.

Inspect `SqlExecutionSummary` for completion status, fetched/result rows, store requests, expression steps, buffer accounting, the snapshot boundary, and errors. `EXPLAIN ANALYZE` executes the query and reports actual counters.

## Execution strategies and diagnostics

For an unfiltered `COUNT(*)` window, Maryk can count a bounded frame from
its endpoints. Moving frames with simple filters update counts and
fixed-scale exact totals as rows enter and leave. For `DISTINCT`, the
last occurrence of a value must leave before the value stops contributing.
Simple filtered minima and maxima track only candidates still in the frame.
Subquery filters and floating-point sums use ordinary frame evaluation.

Consecutive functions over the same named window or matching inline column
orders share partitioning and stable sorting. Each function still evaluates
its own frame and arguments. Constant `RANGE` offsets let the frame boundaries
advance through each sorted partition in one pass.

During one execution Maryk can reuse up to eight compiled `LIKE` patterns
and eight lookups for repeated `IN` or `NOT IN` predicates with at least
16 terms or uncorrelated result rows. Lookups cover scalar values including
typed keys and enums. Exact numbers qualify when equal to a signed or
unsigned 64-bit integer. Lookups remember nulls and only index the compatible prefix
reached in normal evaluation order. Computed list terms and correlated
subqueries still use ordinary comparisons. Re-executing a
prepared statement starts with fresh bindings and lookups. The optional
buffers count toward the reported peak and are discarded when other
operations need the space.

`LIKE` walks the input by Unicode code point. `SUBSTRING` locates the requested boundaries directly in the
input. For example, `SUBSTRING('a😀b', 2, 1)` returns `'😀'`, and
`'a😀b' LIKE 'a_b'` is true. Both operations still consume expression
steps as they scan text.

Eligible aggregates, including eager arithmetic around aggregate calls, retain
incremental state per group rather than every source row. HAVING queries can use
this path for safe COUNT/MIN/MAX calls. Lazy branches, unsafe argument expressions
and HAVING queries involving SUM/AVG keep bounded retained groups so execution
preserves lazy errors and NULL semantics. DISTINCT aggregate state remains bounded
by the buffer budget; the fallback never relaxes limits.

An `ORDER BY` alias or ordinal reuses its selected value. For example, sorting
by the alias of a correlated subquery does not issue a second read for each
row. Local sorts check the input order first. Already ordered rows need no
scratch buffer, and strictly descending rows can be reversed without changing
the order of ties. Other inputs use a stable merge with one temporary buffer.

An inline table in `FROM` can pass rows directly to its consumer. Common table
expressions and independent inputs reused across correlated queries can still
require a cached result.

`SELECT DISTINCT` and `UNION` keep the first row for each SQL key. With a
finite `LIMIT`, the output buffer can keep only the first `LIMIT + OFFSET`
distinct rows, or the best such rows when the order comes from selected values.
For example, `SELECT DISTINCT category FROM items ORDER BY category LIMIT 5`
needs at most five candidate rows and their keys, even with many categories.
All input expressions still run. `INTERSECT` and `EXCEPT` track matches on
distinct left rows. Their `ALL` variants preserve the order of left occurrences
and initially count distinct right keys. Before the count index would exceed
the number or estimated bytes of retained left rows, it switches to left keys.
Earlier matches survive the switch. Both operands still run to completion.
When the set result needs sorting, matching rows are compacted in place so the
count index can be released before sorting.

An unfiltered streaming scan requests at most the remaining `LIMIT + OFFSET`
rows, including on the final page. Local sorting, filters, joins, grouping,
windows and duplicate elimination can require more input than the output size.

For a simple streaming scan, `EXISTS` requests one row beyond its offset.
Scalar subqueries retain at most two result rows to detect a cardinality
error and still evaluate subsequent rows for expression errors. Membership
subqueries retain one row per distinct stored SQL value, including null.
Their memory use can grow with the number of unique values.

The shared SQL conformance suite checks fetched rows and peak logical buffer
usage across adapters. `SqlBufferTest` also compares larger inputs and both
directions of asymmetric set operations. Run the source checks and SQL
regressions together with `./gradlew :store:test:jvmTest :sql:jvmTest`.

`SqlBufferCombinationsTest` generates reproducible inputs and compares set
operations, joins, grouping, membership, windows and pagination with Kotlin list
operations. It repeats each query at its measured peak, just below the peak and
with room for a collected result. To run a larger sample and bypass cached results,
use `MARYK_SQL_BUFFER_SEEDS=10000 ./gradlew :sql:jvmTest --rerun --tests '*SqlBufferCombinationsTest*'`.

Local ordering with a finite limit uses a stable heap for the best
`LIMIT + OFFSET` rows. Oversized prefixes and distinct results with separately
computed order expressions fall back to sorting within the buffer limit.
Simple, safe record-key ordering can scan in native key order.
A declared scalar property index can also supply ordering when a WHERE predicate
excludes missing values and its type has compatible byte ordering. Text, floating
point, decimal, reversed-storage and transformed index ordering stays local. An indexed path can
scan the index without scanning the table; normal fetch/work budgets still apply.
Sparse indexes and incompatible encodings never define SQL row membership.

For a single table with a standalone `WHERE code IN (...)` on a unique
top-level text property, SQL can resolve up to 128 literal or parameter
values through the live unique index. When scans are allowed and the list
contains at least 16 terms, one projected page checks for clustered matches
before probing the remaining claims. The executor fetches the matching keys
in order and rechecks the predicate. For `ORDER BY __key`, it restores the
requested key order even if a Get omits or reorders records, before applying
`OFFSET` and `LIMIT`. NULL terms and duplicate claims do not
add lookups. The executor keeps the ordinary scan path for staged transactions,
reads including deleted records, incompatible ordering or insufficient
budget for the additional lookups. That path still requires scan permission.

A single reference-to-record-key equijoin uses page-sized batched Get requests.
Other joins use bounded local hash or nested-loop execution. Conditions with
dynamically typed operands use nested loops so a comparison error is evaluated
even when a later equality would discard the pair. No optimizer assumes
that filtering a LEFT JOIN input is equivalent to filtering its result. These
strategies live in common code and use the same public requests on every store.

`prepared.explainPlan()` exposes a structured logical plan. `explain()` remains a
readable rendering; `EXPLAIN ANALYZE` adds execution evidence. Each
`SqlExecutionSummary.accesses` entry reports a table, actual GET/table-scan/index-scan
path, the index encoding when supplied by the store, requests and fetched rows.
Unknown native paths are reported explicitly. Counters describe public store
requests, not hidden physical index visits or exact heap allocation.

Capabilities report `complexCollectionExpansion`, `boundedWindowFrames` and
`joinedMutations`; joinedMutations requires the store's serializable transaction
capability. Memory, RocksDB, FoundationDB, IndexedDB and remote stores use this same
common SQL implementation. Backend historical-read capability remains independent.
