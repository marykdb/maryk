# Serializable transactions

Use `store.transaction { tx -> ... }` for an interactive read/write transaction,
or `store.beginTransaction()` when the caller owns the lifecycle. Import these
extensions from `maryk.datastore.shared`. Memory, RocksDB, FoundationDB and the
native IndexedDB byte store implement the same contract; Remote forwards the
backend's transaction capability.

```kotlin
import maryk.datastore.shared.transaction
import maryk.core.query.responses.TransactionStatus

val result = store.transaction { tx ->
    val existing = tx.execute(Person.get(key)).response.values.single()
    tx.execute(Person.change(key.change(Change(nameRef with "Updated"),
        lastVersion = existing.lastVersion)))
    tx.execute(Person.get(key)).response.values.single()
}
if (result.commit.status == TransactionStatus.Committed) {
    useCommittedResult(result.value)
}
```

The scope supports finite `Get`, `Scan`, `Add`, `Change` and `Delete` requests,
including hard deletion and repeated writes to a record. Reads see earlier staged
writes. Point reads, range predicates, empty scans and decisions based on other
models are protected by a datastore-wide revision fence. A concurrent Maryk writer
can cause an explicit `Conflict`, including a writer to an unrelated record.
No changes are published when a preview, validation or conflict check fails.
These conservative conflicts provide serializable isolation without keeping a
native database transaction open while application code suspends.

An interactive opening requires a datastore revision and staging version.
The client rejects an opening response that omits either value.

## Staging and savepoints

Choose when you need the store to validate your work. For a loop of 100
writes, these paths submit the same 100 entries once at commit. They differ
in the work done before commit.

| Call | When to use it | Preview entries submitted |
| --- | --- | ---: |
| `tx.stage(write)` for each write | No provisional result needed | 0 |
| `tx.executeBatch(requests)` once | Need all provisional results together | 100 |
| `tx.execute(request)` for each write | Each next decision depends on the preceding result | 5,050 |

```kotlin
val imported = store.transaction { tx ->
    for (person in people) tx.stage(Person.add(person))
}
check(imported.commit.status == TransactionStatus.Committed)
```

`stage` copies an Add, Change or Delete request into the private journal
and checks local limits. It sends nothing and returns no provisional result.
The next `execute`, `executeBatch` or commit validates all entries in order.
For example, a duplicate key can surface on a later read. Use the zero-based
`failedRequestIndex` to locate the failing entry in the complete journal.
Current reads through `execute` include deferred writes. A batch returns only
the responses for its own entries. Each of these previews replays the journal
so far, which accounts for the 1 + 2 + … + 100 entries in the last row.

Savepoints retain journal positions. `savepoint`, `rollbackTo` and `release` support nested
work. A statement validation/limit failure can recover to an earlier savepoint;
a revision conflict requires a new transaction. `rollback` discards staging.
The scope waits for its child coroutines before releasing a savepoint or submitting
the outer commit. Cancelling a scoped savepoint discards its staged writes.
Cancelling an in-flight preview discards that statement and preserves earlier
staged work in a manually managed transaction.
Read-only scopes use `transaction(readOnly = true)` or
`beginTransaction(readOnly = true)`. Use a savepoint to nest work on the same
datastore. A nested scope on a different datastore has its own commit or
rollback. Requests sent to the outer datastore from within that scope still
obey the outer transaction and its read-only setting.

Use a read-only transaction when you need commit-time validation. For a
short, consistent view of current FoundationDB data without that validation,
use [readAtNativeSnapshot](../../../store/foundationdb/docs/configuration.md#snapshot-lifetime-and-shutdown).
For historical pages that must resume later, use
[readAtSnapshot](reads-writes.md#read-several-results-at-one-version) with
retained history and a stable Maryk cutoff.

## Read committed rows without replaying the journal

Use `tx.executeCommittedRead` for a Get or Scan that should ignore staged
writes. Each call sends just that request and returns its `ValuesResponse`
directly. The transaction still checks its opening revision at commit and
charges the read against its operation, key and row limits.

A read-only transaction can fetch current rows this way. For example,
read the first page of people and look up the
first record in full only when the page contains a match.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.transaction

val result = store.transaction(readOnly = true) { tx ->
    val names = Person.select { +lastName }
    val page = tx.executeCommittedRead(
        Person.scan(select = names, limit = 20u, allowTableScan = true)
    )
    val first = page.values.firstOrNull() ?: return@transaction null
    tx.executeCommittedRead(Person.get(first.key)).values.singleOrNull()
}
if (result.commit.status == TransactionStatus.Committed) {
    println(result.value?.key)
}
```

The second request avoids replaying the scan. Use the result only after
checking the commit status because another writer can cause a conflict.
For independent reads with no shared consistency requirement, use ordinary
Get and Scan requests.

In a writable transaction, pass an explicit `toVersion` to
`executeCommittedRead`. Use `tx.execute(request).response` when a current read
must include your pending edits.

## Provisional results

`tx.execute` returns a `TransactionStep` marked provisional. Its versions identify
staged records and are rebound when later staged requests use `lastVersion`.
Commit assigns ordered durable versions and returns mutation responses; update
notifications are emitted in journal order after publication. Staged responses,
including SQL RETURNING versions, must not be treated as committed receipts.
The callback value can retain provisional metadata after commit; use the commit
responses when durable mutation versions are needed.
The ordered version range is checked before applying journal members. If it
would overflow the store clock, the transaction aborts without publishing writes.
Read-only previews can still inspect the last valid record version. Their
operation numbers stay private. A commit still needs room on the store clock.
The scoped callback runs on the shared datastore dispatcher. Ordinary store
`execute` calls inside it join that scope. Replication and subscriptions belong
outside the transaction.

## Tracked writes

`stageTracked` defers an Add, Change or Delete exactly like `stage` and gives
you a typed handle for its committed response. It adds no preview request.
When the callback returns one handle, use `committed()` on the result.

```kotlin
import maryk.core.query.requests.changeIfCurrent
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.committed
import maryk.datastore.shared.transactionWithRetry

val result = store.transactionWithRetry { tx ->
    val row = tx.execute(Person.get(key)).response.values.single()
    tx.stageTracked(row.changeIfCurrent(Change(nameRef with "Updated")))
}
if (result.commit.status == TransactionStatus.Committed) {
    val status = result.committed().statuses.single()
    check(status is ChangeSuccess)
    println(status.version)
}
```

For several writes, keep their handles and call `tx.committed(handle)` on the
originating transaction. Each response belongs to that specific request, even
when later writes change the same record. Reads have no committed response.
A handle cannot cross attempts or survive rollback of its write. Savepoint
release preserves the writes. No response is available during staging or
while the outcome is uncertain.

The scoped result exposes the callback value only on confirmed success.
If you need to resolve a handle after a lost acknowledgement, retain it
alongside the transaction, call `tx.resolveCommit()` and check for
`Committed` before calling `tx.committed(handle)`.

## Atomic requests inside a transaction

An atomic request executed through `tx.executeAtomic(...)`, or through the same
built-in store inside its scoped callback, joins the outer journal. Its guards
are checked before that group's writes against the current staged view. It returns
`AtomicStatus.Staged`; the outer commit determines durability and recovery. The
inner change-set ID does not create an independently committed retry receipt.

## Retries and commit recovery

Maryk checks that the preview matches the submitted operations, including the
order of Add keys and the number of per-record results. A malformed preview
aborts the transaction before submission. A malformed commit acknowledgement
is different. The store may have published the writes already. Keep the handle
and call `resolveCommit()` to retrieve the original receipt.

The callback runs once by default. `transactionWithRetry` explicitly retries the
whole callback after an aborted conflict, up to three attempts with short backoff.
A later conflict cannot trigger a retry after an explicit commit has succeeded
or while that commit is still uncertain. Keep
external side effects after a successful commit. `result.transaction` retains the
handle for an uncertain outcome; call `resolveCommit()` on that handle. A submitted
commit cannot be rolled back. If a callback is cancelled before submission, the
scope discards its staged work. Cancellation during submission or reply delivery
exposes `TransactionCancellationException.transaction`. Call `resolveCommit()`
on that handle from an active coroutine. It returns an already confirmed receipt
locally. Avoid starting a second transaction to repeat a write whose outcome is
still uncertain.

The scope deadline limits how long the client waits. A confirmed commit wins
even if its response arrives as the deadline fires. If the callback committed
explicitly and then timed out, the result contains the receipt and a null
callback value. An unconfirmed submission returns `OutcomeUnknown`.

If you supply a `TransactionRequest` ID, use a nonblank Unicode string of at
most 128 UTF-16 code units. An unpaired surrogate fails request construction.

Persistent stores record a successful receipt in the same native commit as the
writes. Resolution resubmits the exact normalized journal: matching receipts
return the original response before checking stale revisions, while a different
journal with the same committed ID fails explicitly. An absent receipt alone
never establishes rollback. Commit recovery may finish after the original scope
deadline; it always resubmits the original request. If notification delivery fails
after publication, live listeners terminate with an error so they cannot remain
silently stale.

### Receipt retention

Each successful stream group has the same replay guarantee as an explicit
transaction. Memory retains receipts until close. RocksDB, IndexedDB and
FoundationDB persist them independently of record history. Deleting a record
does not release its receipt. A late retry must still return the original
acknowledgement without recreating that record.

Stores automatically write a compact v4 receipt when they can reproduce every acknowledgement
from the verified request and commit header. This includes explicit-key Adds,
Changes without extra results, soft and hard Deletes, and combinations of them.
Atomic mutations share a version. Ordered journals assign a tick to each
member, including Get and Scan. Reads have no slot in the committed reply.
For example, Add → Get → Change → Delete ending at version 104 returns
mutation versions 101, 103 and 104. All targets of one member share its tick.

Recovery verifies the full fingerprint before rebuilding the reply. It never
reads current rows or reruns queries. A single unexpected version (such as a
no-op), check-only Change, allocated map key or index update keeps the entire
receipt in full form. IndexedDB now includes secondary index updates in
ChangeSuccess alongside generated changes, matching the other stores. Existing
receipts retain their original responses. The full response byte limit applies.

The reader accepts untagged receipts and the released (v1), full (v2),
protected (v3) and compact (v4) formats. Protected stores wrap either v2
or v4 in the same context-bound v3 envelope. No existing receipt is rewritten.
Current readers replay both full and compact receipts. Earlier readers may reject compact receipts, including encrypted ones. Upgrade every reader before writing or use a separate cluster. Keep a pre-upgrade backup if rollback is required.

Budget for storage keys, encryption and backend metadata. FoundationDB stores a manifest and chunks of up to 80,000
bytes. Its short-lived delivery markers have a separate cleanup lifecycle.
Remote also binds recovery to the accepting server and backing store.

There is no automatic expiry. Removing receipts by age would let an old commit
ID execute again. Retain them with their store. A portable data restore starts
a new lineage, so reconcile pending work before resuming imports there.

### Receipt storage statistics

```kotlin
import maryk.datastore.shared.receiptStorageStatistics

val stats = store.receiptStorageStatistics()
if (stats != null) {
    println("Receipts ${stats.receiptCount}, logical bytes ${stats.totalBytes}")
}
```

Memory updates totals at publication and counts UTF-8 bytes for transaction
IDs. Persistent engines scan the retained namespace in bounded pages on demand.
Use this diagnostic off the write path. Concurrent writes can appear between
pages, so pause writers for an exact inventory. Remote clients and adapters
without local diagnostics return null. Query the server's backing store instead.

- `receiptCount` counts logical receipts, including legacy and encrypted ones.
- `compactCount` counts visible v4 values. `protectedCount` counts encrypted
  envelopes without decrypting them or counting their inner formats.
- `entryCount` counts individual entries, including FoundationDB manifests and
  chunks. `keyBytes` and `valueBytes` sum the raw stored keys and values.
- `totalBytes` adds those two byte counts. It excludes engine compression,
  indexes, clock metadata, origin bindings, delivery markers and allocator overhead.

## Streaming writes

Use `writeStream` for a flow of independent Add, Change or Delete requests when
earlier groups may remain committed. Keep one business invariant in a single
request or use an explicit transaction. Successive flow elements can commit
separately, even when they arrive together.

```kotlin
import maryk.datastore.shared.WriteStreamOptions
import maryk.datastore.shared.WriteStreamResult
import maryk.datastore.shared.writeStream

val result = store.writeStream(requests, WriteStreamOptions(maxItems = 100)) {
    reportCommittedCount(it.committedItems)
}
when (result) {
    is WriteStreamResult.Completed -> finish(result.progress)
    is WriteStreamResult.Failed -> reportFailure(result.batchStart, result.failedItem, result.failure, result.cause)
    is WriteStreamResult.OutcomeUnknown -> recover(result.transaction, result.batchSize)
}
```

The collector freezes each request and its generated keys once. It collects the
upstream flow once, with a rendezvous channel and a single writer. A pending
send and the next request at a byte boundary can exist alongside a buffered
group. The writer opens no transaction while waiting for input. Empty flows do
no writes. Nested use inside the same store's transaction is rejected.

On stores with atomic support, a group of distinct single-record adds,
unconditional changes and soft deletes can commit in one submission. This
uses the atomic journal and a shared commit version. A recovery handle for
such a group has no preview and reports zero as its staging version. Avoid
inferring per-record order from version numbers within a group.

Repeated targets, checks, version conditions, hard deletes and multi-object
requests use the ordered transaction path. Maryk selects the path before
submission. Both paths use the same deadline, response validation, cancellation
handle and exact-journal replay. An uncertain reply never triggers a switch
to the other path.

By default the writer flushes at 500 requests, 768 KiB of encoded journal
members, 250 ms from the first buffered request, or normal source completion.
Use `Duration.INFINITE` to disable the timer. The time bound controls buffering,
not commit latency. One request can contain multiple objects and exceed the
byte target. The store still checks the exact commit envelope, mutations,
response and storage budgets. A confirmed aggregate limit rejection halves the
group and lowers the next group size. The writer never subdivides a request.
A single request exceeding a hard limit stops the stream.

Only confirmed conflicts get fresh transactions, with the same three-attempt
policy as `transactionWithRetry`. A lost acknowledgement triggers one
`resolveCommit()` on the original transaction. If still uncertain, use the
returned handle to resolve that same ID. Advance by `batchSize` only after a
confirmed commit. Cancellation propagates, including
`TransactionCancellationException` during commit recovery.

Progress counts confirmed requests, groups and encoded commit bytes. Retries
count conflict retries. A failure reports the first unconfirmed offset and,
when available, the zero-based offending request. An upstream exception
discards pending writes. A progress callback runs after publication, so its
failure includes the just-committed group. The callback is not a durable
checkpoint. For crash recovery use stable application identities and reconcile
before replaying, or store the checkpoint together with the writes in an
explicit transaction. Generated keys are stable only within this collection.

For a known bounded set, compare a multi-object Add, `executeAtomic`, or
`transactionWithRetry` with `stage`. The stream adds grouping and recovery
overhead. Run the opt-in JVM comparison with the desired engine
(`memory`, `rocksdb`, `foundationdb`, or `remote`):

```sh
MARYK_WRITE_STREAM_BENCHMARK=1 ./gradlew :store:memory:jvmTest --tests '*WriteStreamBenchmarkTest*' --rerun
```

The comparison rotates path order, warms up twice and reports seven samples
per path. It reads back every value outside the timer. `orderedStream` hides
atomic support to measure the ordered path on the same store as `stream`.
The local engines also time statistics collection after all writes. Memory
compares full and compact receipt sizes, encoding and replay on the same
verified commits, using precomputed fingerprints to exclude request hashing.
The codec measurements rotate order and use five warm-ups and seven samples.
Separate 64-row Change, soft Delete and mixed Get/Change/hard Delete cases
measure end-to-end commit and retry latency, with seed writes outside the
timer. They also report the average retained key and value bytes on local
stores. Mixed codec samples instead repeat Add/Get/Change/hard Delete per key.
The opt-in FoundationDB run uses a 512 MiB storage budget for its disposable server so
it can retain every round's history. Regular tests retain their 256 MiB budget.
Single and multi-object
ordinary adds and FoundationDB's concurrent `bulkAdd` allow individual failures.
The other paths commit two atomic groups per run. Remote uses a loopback
server backed by Memory.

## Capabilities and limits

`store.transactionCapabilities` is null for unsupported adapters. The fixed
scope defaults are 30 seconds, 2,000 journal requests, 1,000 record mutations and
64 savepoints. Request and response payloads are capped at 1 MiB. Both referenced
read keys and cumulative returned read rows are capped at 100,000 and reported as
`maxReadKeys` and `maxReadRows`. Individual Scan requests already enforce a
100,000-row page limit; the transaction also bounds cumulative returned rows.
Memory bounds copied staging nodes to 100,000; RocksDB and IndexedDB
bound staging work to 4 MiB. FoundationDB bounds each native attempt to 4.5 seconds
and 4 MiB, with its 10,000-byte key and 100,000-byte value ceilings. Its native
transaction exists only for a replay attempt. These limits fail explicitly;
no transaction is split into multiple commits. Include [retained
receipts](#receipt-retention) in storage estimates.

### Measuring the journal

`transaction.encodedRequestSize()` measures the current commit. For a journal
of staged writes to one model it reuses the byte count maintained by
`stage` and `stageTracked`. Measuring a proposed batch can still traverse
the whole journal. Pass a list of proposed requests to include them in the
measurement, or an `AtomicRequest` to include its expanded guards and mutations.
Set `commit = false` for preview bytes. The call leaves the journal, savepoints
and store untouched.

```kotlin
val size = transaction.encodedRequestSize(listOf(changeRequest))
check(size.fits) { "Commit needs ${size.requestBytes} bytes, limit ${size.maxRequestBytes}" }
```

For a prepared `TransactionRequest`, import
`maryk.datastore.shared.encodedRequestSize` and use
`store.encodedRequestSize(request)`. Both forms measure the serialized request.
Response limits, conflicts and backend work budgets are checked during execution.

## Supported operations and ownership

Submitted request values, keys and predicates are copied into the client journal.
Changes to caller-owned collections cannot alter a previously staged operation.
For a direct `executeTransaction` or `executeAtomic` call, the store takes its
own copy before queuing the request. The receipt and the committed operations
use the same submitted contents.
Check-only Change requests are allowed in read-only scopes. Record creation uses
Add; generated replication changes are rejected before staging. A single mutation
request targets each key once. Use separate requests or `executeBatch` for ordered
repeated writes to one key; this prevents same-version changes from skipping a
later write or check. Replication, live
subscriptions and unresolved Remote Inject batches cannot join a transaction.

`AtomicRequest` remains the one-shot convenience for a prepared write set with
initial-state checks. It commits through this transaction engine. Its restricted
write-set shape is distinct from the interactive transaction journal, and does
not promise serializable protection for reads performed before submission.
