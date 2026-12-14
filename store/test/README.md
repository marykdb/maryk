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
