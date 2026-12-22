# Query data

Build a typed request from a model and pass it to an open store. The same
Kotlin code works with a local store and a Remote client. The store determines
which indexes, history and transaction features are available.

Follow Jane’s record from a lookup to an edit, or jump to [Common tasks](#common-tasks)
to find a particular call.

## Read a record or a page

### Get

Open Jane’s profile using the key returned when you added her. In the
[First Store Tutorial](https://maryk.io/tutorials/first-store/), put the
calls at the end of the Memory store’s `use` block with `val store = this`
and `val key = added.key`. Put the imports at the top of the file.

```kotlin
import maryk.datastore.shared.getOrNull

val person = store.getOrNull(Person, key)
if (person != null) println(person.values { firstName })
```

A missing, soft-deleted or filtered-out record gives you `null`. A failed
request still throws. The helper builds a [Get](query/reads-writes.md#get)
for you. Use the request directly when you need the full response.

```kotlin
import maryk.core.query.requests.get

val request = Person.get(key)
val response = store.execute(request)
val row = response.values.singleOrNull()
```

### Scan

To show a list before the user chooses a person, ask for a page. A
[reference graph](reference-graphs.md) limits each row to the fields the
list displays. The store still returns the key and whole-record version.

```kotlin
import maryk.core.models.graph
import maryk.core.query.requests.scan

val names = Person.graph { listOf(lastName) }
val people = Person.scan(select = names, limit = 20u, allowTableScan = true)
val page = store.execute(people)
val more = page.nextCursor?.let { cursor -> people.withPage(cursor) }
```

Pass `more` to `store.execute` when the user asks for another page and the
cursor is present. This small example permits a table scan. For larger
collections, [choose a key or index](index-recipes.md) that fits the filter
and order. A [scan cursor](query/reads-writes.md#continuing-a-scan) marks a position.
Use [one historical cutoff](query/reads-writes.md#read-several-results-at-one-version)
when pages must reflect the same retained version.

## Edit the row you opened

Keep the original `person` from the lookup while the user edits Jane’s
surname. If another writer changes the record while the user types, the
version guard rejects the stale edit.

```kotlin
import maryk.core.query.changes.Change
import maryk.core.query.pairs.with
import maryk.core.query.requests.changeIfCurrent
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.ValidationFail

if (person != null) {
    val edit = person.changeIfCurrent(Change(Person.ref { lastName } with "Chen"))
    val status = store.execute(edit).statuses.single()
    when {
        status is ChangeSuccess -> println(status.version)
        status is ValidationFail && status.versionMismatch != null ->
            println("The record changed. Review the latest values before saving.")
        else -> println(status)
    }
}
```

A [targeted change](query/reads-writes.md#guard-a-change-from-a-projected-read)
leaves fields outside the edit alone. Keep the draft if the guard fails.
Reapply it only after the user has reviewed the newer row.

## Keep a screen current or inspect the past

For a live list, reuse the scan that describes the first page. Collect
`store.observeRows(people)` while the screen is visible. The first emission
contains the current rows, then each event gives you an updated list.
[Build an Editable Live List](https://maryk.io/guides/build-an-editable-list/)
shows what happens when two people edit the same task.

### Get/Scan Updates

Use [updates](query/updates.md#getscan-updates) when you need individual
events or a checkpoint to resume synchronization. The checkpoint belongs to
the query. The version used to guard an edit belongs to one record.
[Applying replicated changes](query/updates.md#applying-replicated-changes)
also requires preserving the original versions and order.

### Get/Scan Update History

To show the newest edits first, page through [update history](query/history.md#getscan-update-history).
Enable `keepAllVersions` and `keepUpdateHistoryIndex`. Use
[`historyStates`](query/history.md#read-the-selected-state-after-each-event)
to show the selected fields after each edit, including unchanged values.

Use [Get or Scan Changes](query/history.md#getscan-changes) for field
revisions grouped by record. Multiple versions require `keepAllVersions`.
Scan Changes restricts filtering and ordering to immutable paths.

## Choosing a write boundary

For an ordinary [Add](query/reads-writes.md#add), [Change](query/reads-writes.md#change)
or [Delete](query/reads-writes.md#delete), check each status. One record can
succeed while another fails. When all writes must succeed together, choose
the boundary according to when you know what to write.

### Atomic

Use an [atomic request](query/atomic.md) when you know all writes and checks
up front. For example, create a task and update a project counter together.
Each record can be written once. Guards check the initial state, so they
can protect known records but cannot protect the result of an earlier scan.
If the acknowledgement is lost, [retry the same request and ID](query/atomic.md#retries-and-uncertain-outcomes).

### Serializable transactions

Use a [transaction](query/transactions.md) when a read determines the writes.
For example, archive a project only if a scan finds no unfinished tasks.
The transaction protects that empty result against concurrent inserts.
A conflict can require retrying the decision.

A transaction can also change the same record repeatedly, use savepoints
or hard-delete records. Current reads through `tx.execute` see earlier
staged writes. Use the committed response for durable keys and versions.
If the acknowledgement is lost, call [`resolveCommit()`](query/transactions.md#retries-and-commit-recovery)
on the original transaction before deciding whether to retry.

Check `atomicCapabilities` or `transactionCapabilities` for the store's limits.
Remote advertises the capabilities of its backend. An unsupported operation
fails without falling back to separate writes.

For [SQL writes](../../sql/docs/writes.md), a standalone `execute` uses
serializable autocommit. Use `transaction` to group statements or
`prepareAtomic` to select fixed targets before submission.

## Common tasks

### Find records

| Task | Start with |
| --- | --- |
| Fetch a record by key | [`getOrNull` or `getOrThrow`](query/reads-writes.md#get) |
| Fetch a map or keep one result per input key | [`getByKeys` or `getAligned`](query/reads-writes.md#get) |
| Check visibility or read just the metadata | [`exists` or `getMetadata`](query/reads-writes.md#get) |
| Select the same fields under every map key | [`eachValueGraph`](reference-graphs.md#every-embedded-map-value) |
| Filter and order a page | [`scan`](query/reads-writes.md#scan) |
| Find the first match or require at most one | [`scanFirstOrNull` or `scanUniqueOrNull`](query/reads-writes.md#find-the-first-match-or-stream-keys) |
| Stream a finite result in order | [`scanRows` or `scanPages`](query/reads-writes.md#stream-a-finite-scan) |
| Fill a page using a local filter or transformation | [`scanMatching` or `scanMapNotNull`](query/reads-writes.md#fill-a-page-with-a-local-predicate) |
| Resume after part of a page | [`scanPage` and `cursorAfter`](query/reads-writes.md#continuing-after-part-of-a-page) |
| Bound local scan work and inspect it | [`scanPageWithinBudget` and `readStats`](query/reads-writes.md#continuing-after-part-of-a-page) |
| Run several reads at one retained version | [`readAtSnapshot`](query/reads-writes.md#read-several-results-at-one-version) |
| Capture an exclusive checkpoint for initial sync | [`captureSnapshotVersion`](versioning.md#sync-pattern) |
| Share one short-lived FoundationDB view across current reads | [`readAtNativeSnapshot`](../../store/foundationdb/docs/configuration.md#snapshot-lifetime-and-shutdown) |
| Validate reads against concurrent commits | [`transaction(readOnly = true)`](query/transactions.md#read-committed-rows-without-replaying-the-journal) |
| Count, sum or group results | [Aggregations](aggregations.md) |
| Run a report or ad hoc query | [Maryk SQL](../../sql/README.md) |

### Write records

| Task | Start with |
| --- | --- |
| Save records and check every result | [`add` and `requireAllSuccessful`](query/reads-writes.md#add) |
| Edit or delete the revision I read | [`changeIfCurrent`](query/reads-writes.md#guard-a-change-from-a-projected-read) or [`deleteIfCurrent`](query/reads-writes.md#delete) |
| Find the keys allocated by an incrementing map | [`addedKeys` or `singleAddedKey`](query/reads-writes.md#read-generated-incrementing-map-keys) |
| Make several writes together | [`executeAtomic` or `transaction`](#choosing-a-write-boundary) |
| Import records without previewing every write | [`stage`](query/transactions.md#staging-and-savepoints) or [`stageTracked`](query/transactions.md#tracked-writes) |
| Read committed rows without replaying prior requests | [`executeCommittedRead`](query/transactions.md#read-committed-rows-without-replaying-the-journal) |
| Check the byte limit before submitting | [`encodedRequestSize`](query/transactions.md#measuring-the-journal) |

### Follow changes

| Task | Start with |
| --- | --- |
| Keep a single record or a list up to date | [`observeOne` or `observeRows`](query/updates.md#observe-current-rows) |
| Process individual live events | [`executeFlow`](query/updates.md#opening-a-live-view) |
| Show the selected state after each edit | [`historyStates`](query/history.md#read-the-selected-state-after-each-event) |
| Stream revisions newest first | [`historyEntries` or `revisionVersions`](query/history.md#stream-revisions) |
| See which fields changed per record | [`getChanges` or `scanChanges`](query/history.md#getscan-changes) |
| Page through edits for a key or a model | [`getUpdateHistory` or `scanUpdateHistory`](query/history.md#getscan-update-history) |
| Catch up on missed changes in chronological order | [`getUpdates` or `scanUpdates`](query/updates.md#getscan-updates) |
