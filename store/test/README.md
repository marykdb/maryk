# Maryk Store tests

This subproject contains generic tests for Maryk data store implementations.
It validates storage/retrieval behavior and versioning semantics across engines.

## Usage

To test a specific data store, create a test case that calls `runDataStoreTests(...)`
with your store instance. The suite verifies scenarios such as add/get/change/delete,
scan behavior, and versioning consistency.

## What it protects

- Shared request semantics across Memory, IndexedDB, RocksDB and FoundationDB.
- Key, index and unique handling.
- Current and historic reads.
- Atomic change-sets across models, late validation and unique-conflict rollback,
  version and value guards, competing writes, retry receipts, and suppression of
  notifications for aborted changes.
- Serializable transactions: staged reads, repeated writes, hard deletion,
  savepoints, read-only scopes, predicate conflicts and commit recovery.
- Change and update responses.
- Cursor-paged update history, tied versions, complete selected revisions,
  and creation/deletion events after key reuse.
- Soft and hard deletes.
- Listener/update behavior where supported.

## Bounded reads

`assertScanPageContract` includes a growth test for current and historical
table scans and both index directions. It reads two pages of one or three
records with 16 and then 128 additional records. Local stores enforce a
range-entry budget and check available hydration and index counters.
Historical multi-entry indexes may revisit the previous page to eliminate
duplicates. Remote checks the same keys and cursors over HTTP. Its wire
format omits server work counters.

The same contract inserts 45 large records, then compares a normal scan
with byte-limited pages and row streaming. Both a current table scan and
a descending historical multi-entry index scan must split into multiple
pages and reproduce the original ordered values without omissions or duplicates.

`:store:test:jvmTest` also checks Kotlin production sources under
`store/*/src/*Main` (excluding test and benchmark modules) and `sql/src/*Main`.
The [SQL execution tests](../../sql/docs/execution.md#resource-limits) also
compare buffer peaks and fetched rows on each SQL adapter. Gradle tracks
these files as inputs even when the shared tests themselves have not changed.
The lexer flags explicit unlimited reads, eager collection operations directly
followed by truncation, and unlimited batch accumulation followed by sorting.
These patterns are review prompts. Check that inputs are bounded before
recording a narrow exception with its justification.

For a new engine, run `assertScanPageContract` with `scanPageModels` and
history enabled. Add a lower-level probe if the reader can buffer data
before the logical counters advance. See the [combined command](#history-buffer-regression-checks).

### Measuring growth without recognizing source patterns

JVM engines run `assertBoundedReadAllocations` with `allocationModels` and
version history enabled. Memory, RocksDB and FoundationDB run both with and
without the update history index. Remote uses the index. The same three records stay at each end of
16 and 512 rows. The probes read first and continuation pages in current and
historical table scans and in both directions of an index. After 8 and 128
changes to one record, they exercise projected gets, changes and updates, plus
first and continuation pages of indexed key and table history with and without projection.
After three warmups, the test compares the smallest of seven allocation samples across
all JVM threads, including dispatcher and transport workers. An increase
above 50% plus 16 KiB fails the test. This tolerance allows for driver
bookkeeping. It can miss small increases and excludes native and external
server memory. The Remote fixture includes its loopback server in the JVM.

SQL operators that must read every input can allocate more as input grows.
`SqlRetentionTest` checks whether old input strings remain reachable while
the query is still running. It needs a JVM that honors explicit garbage
collection. Synthetic controls retain every page or allocate temporary arrays
and verify that both detectors reject the regression without production counters.

These tests cover new code reached by their workloads. For a new access path,
add a workload with a known bound. New collection types need no detection rule.

## History buffer regression checks

Run the source checks, shared scan contract and engine-specific probes from the repository root.

```sh
./gradlew :store:test:jvmTest \
  :store:memory:jvmTest --tests '*HistoryBufferTest*' --tests '*SelectionIntegrityTest.currentHistoric*' \
  :store:rocksdb:jvmTest --tests '*SelectionIntegrityTest.currentHistoric*' \
  :store:foundationdb:jvmTest --tests '*SelectionIntegrityTest.currentHistoric*' \
  :store:remote:jvmTest --tests '*HistoryBoundsRegressionTest.projectedCollectionsReplay*' \
  :store:indexeddb:jsNodeTest --tests '*SelectionIntegrityTest*' --tests '*HistoricIndexIntegrityTest*' --continue
```

The [shared checks](#bounded-reads) run in the normal test suites.
Run the allocation and retention probes together with the SQL adapter checks using

```sh
./gradlew :store:test:jvmTest :sql:jvmTest \
  :store:memory:jvmTest --tests '*boundedPageAllocations*' --tests '*SqlConformanceTest*' \
  :store:rocksdb:jvmTest --tests '*boundedPageAllocations*' --tests '*SqlConformanceTest*' \
  :store:foundationdb:jvmTest --tests '*ReadGrowthTest*' --tests '*SqlConformanceTest*' \
  :store:remote:jvmTest --tests '*boundedPageAllocations*' --tests '*SqlConformanceTest*' \
  :store:indexeddb:jsNodeTest --tests '*SqlConformanceTest*' --tests '*ReadGrowthTest*' \
  :store:indexeddb:wasmJsNodeTest --tests '*SqlConformanceTest*' --tests '*ReadGrowthTest*' --continue
```

The Memory fixture allows timestamp searches but fails on decoding old payloads
outside the requested window, creation and one extra revision. The IndexedDB
fixture counts cursor rows, limits batch sizes and checks both scan directions
against the full expected ordering. Include the same checks for new historical
read paths, since a small response alone says little about intermediate work.

The IndexedDB growth test observes the first batch returned by the browser for
table and index scans, changes, updates and history pages. A history page can
read one extra event to decide whether to return a cursor. Sparse filters may
need larger follow-up batches. Unordered updates from version zero can require
ranking the whole table by recency, so the table-page probe starts at version one.

The JVM probes also compare opening and cancelling a table or index subscription
and changing two records as the table grows. The state backup writer checks
chunk size and total records on all five stores. On IndexedDB the test also
observes the first physical backup page. Chunk counts cannot measure peak
memory during archive encoding and restore.

IndexedDB verifies that a historical index rebuild starts emitting batches
before the last snapshot of a deep record arrives. `AtomicStagingTest` checks
the merged prefix with pending puts and deletes. On RocksDB,
`RocksDBIndexRebuildHistoryTest` forces small revision pages across overlapping
qualifiers. `HistoryScanWindowTest` exercises 4,096 equal revisions and checks
that a three-key window retains at most six candidates during selection.

`ShortHistoryWindowTest` checks that an IndexedDB projection skipping 260
revisions compares snapshot keys in pages of 128 and still reports a missing
change at a page boundary. RocksDB and FoundationDB use `HistoryRevisionWindow`
when verifying complete history indexes. Its tests force duplicates across
fields, page boundaries and records. Histories with at least 16,384 distinct
revisions for one record can require another pass over that record. Descending
revisions after the creation anchor need at most one extra pass. Interleaved
histories can require multiple passes. Scoped queries keep their existing scan
range.

The scan cache tests check that repeated rejected keys and absent values stay
bounded. Already emitted keys must stay separate because dropping them could
return a duplicate row.

### Subscriptions and memory outside the JVM heap

`assertSubscriptionGrowth` runs two consecutive subscriptions on each store.
The first consumes 256 ordinary writes to a three-record window. The second
replays 256 changes spanning seven days of hybrid logical clock time and checks
the delivered revisions and values. Network timers and the host clock run at
normal speed. On the JVM, weak references track delivered events every 128 updates
and after cancellation. The probe allows eight reachable events in flight
and two after cancellation. The direct buffer pool must stay within 16 MiB
of its initial size. This exercises repeated delivery and cancellation over
many mailbox capacities. It does not simulate hours of idle time.

RocksDB flushes the key column family, warms the cache, then reads all pages
four more times. The probe checks pinned blocks, cache capacity and table
reader memory. These counters and the JVM direct buffer pool cover specific
allocators. Other native allocations can escape detection.

`ServerReadGrowthTest` uses the managed FoundationDB server PID from Gradle
and checks its process name before sampling RSS via Linux procfs or macOS
`ps`. It reads the same 1 MiB of values 80 times and checks for growth of
32 MiB or more between the second and fifth rounds of 16 reads. RSS includes
server caches and background work. The probe also counts physical history
rows for small pages, continuation, sparse key matches and revision ties.
It covers a separate local server process. Remote uses an in-process HTTP
server. Neither fixture measures a distributed production cluster.

Run the isolated memory probes on macOS or Linux with HotSpot using

```sh
./gradlew :store:rocksdb:runRocksDBMemoryProbe :store:foundationdb:runFoundationDBClusterMemoryProbe
```

Each probe runs in its own JVM with a fixed, pre-touched heap. It samples
process RSS and HotSpot native committed memory excluding the Java heap
after each of 24 rounds of 24 scans. A rise of 64 MiB above round two
fails the probe. RSS includes allocator caches and third-party native
libraries. HotSpot tracking only covers memory accounted for by the VM.
Neither metric identifies individual native allocations.

The FoundationDB probe creates three temporary server processes on loopback,
each with its own zone and machine ID. It waits for healthy double replication,
uses separate reader and writer connections, and samples each server's RSS.
It cleans up its own cluster on exit. All processes share one physical host.
`ClusterUpdateLogReliabilityTest` separately advances the pruning cutoff for
14 simulated days and checks both active and lagging consumers.

## Adding tests

Add generic behavior here when every store should pass it. Add engine-specific tests in the engine module when behavior depends on RocksDB, FoundationDB or native platform details.

`CareQueryRegressionCases` holds the shared scan and history regressions;
backend test classes supply isolated stores and execute those cases.
`HistoryBoundsRegressionCases` exercises native revision limits, soft-delete and
restoration windows, projections, tied cursors with writes between pages, key
reuse, ordered durable transaction revisions, complete atomic revision payloads,
filtering before limits, rollback and savepoint history across every engine and Remote.
`ModelContractRegressionCases` covers inclusive composite date boundaries on current
and historic cursor pages in both directions, variable string prefixes, complete
list/set/map transaction replacements, atomic empty replacements and retries,
nullable removal, and collection/missing-property Checks with rollback. Run it on
Memory, RocksDB, FoundationDB, IndexedDB and Remote.
`HistoricalOwnershipConformance` checks reversed valid record histories,
equal-version ownership transfers and key reincarnation. Its explicit erasure
expectation preserves Memory's archived values and persistent stores' hard erasure.
Keep regressions with the implementation commit that fixes them. Native RocksDB
iterator-loop regressions also use an iterator budget because a coroutine
timeout cannot interrupt a runnable native scanner.

## Reproducing ordered replay failures

The `seededOrderedReplayChecksEveryEvent` tests run the same bounded schedules on
Memory, RocksDB, FoundationDB, IndexedDB, and Remote, with history enabled and
disabled. Each schedule applies writes before the opening, interrupts delivery
at a chosen snapshot prefix, applies writes independently while delivery is
paused, then resumes and checks subsequent live events. The paused subscription
can report a gap during these writes. The next opening must rebuild the view. The model computes expected rows by filtering
and sorting its own primary records. It compares the client view after each
delivered event. The datastore supplies the actual committed revision numbers.

The test reports the seed, history mode, failing phase and event ordinal, and
original and minimized replay tokens. The reducer repeats a candidate on a
fresh store and keeps it only when the phase and failed invariant match. It
tries removing commands from either side of the interruption and moving the
cut earlier. A failure message says whether minimization reached its limit.

To reproduce one seed or replay the exact minimized commands, use the
corresponding call inside the backend's existing test fixture, then run
`seededOrderedReplayChecksEveryEvent` for that backend.

```kotlin
assertOrderedReplayStateMachine(seeds = listOf(17)) { attempt ->
    withStore(history, attempt)
}
assertOrderedReplayStateMachine(replay = "17/1/d1:2/r2:3") { attempt ->
    withStore(history, attempt)
}
```

The test controls write and subscription boundaries through the public
datastore API. Keep the fixed Lean traces, native journal and snapshot race
tests, and Remote transport fault tests to cover their respective boundaries.

## Transaction histories and historical queries

The transaction contract runs fixed schedules in which clients overlap on an
indexed range. The checker compares the recorded reads and committed writes
with a plain serial model, checks the accompanying cross-model writes, and
resolves one lost commit response. IndexedDB and FoundationDB also run the
fixed schedules through separate store handles. The Memory JVM suite and the
scheduled FoundationDB job run all 90 orderings of three starts and their
three corresponding commits. Each
start groups the read and staging work into one step. The three actors use
individual previews, a batch and deferred writes respectively. The checker
also rejects an unnecessary abort when the revision has not changed.

This command runs the same enumeration across two FoundationDB connections.

```sh
MARYK_TRANSACTION_HISTORY_SEEDS=all ./gradlew :store:foundationdb:jvmTest --tests '*ScheduledTransactionHistoriesTest' --rerun
```

For seeded sampling, replace `all` with a count from 1 to 100. Failures
include the schedule and, where applicable, the seed. Positive actor
numbers open and stage transactions. Negative numbers submit their commits.

FoundationDB and IndexedDB also test two competing cross-model commits through
separate handles. A reader spanning the commits must see a consistent state or
receive an explicit conflict. A fresh reader must see both writes from the winner.

The historical query test builds an independent record-version ledger and
compares its results with complete scans and concatenated cursor pages. Its
fixed seeds cover composite indexes, equal index tuples, both sort directions,
soft deletion and restoration, and reuse of a hard-deleted key.
