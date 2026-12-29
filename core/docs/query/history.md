# History and revision paging

Read a record at a past version, inspect its field changes or page through
recent edits across a model. Choose a request based on the result you need.

| Question | Request | Result |
| --- | --- | --- |
| What did the record look like then? | [Get or scan with `toVersion`](reads-writes.md#get) | Values at a cutoff. |
| Which fields changed on each record? | [Get or scan changes](#getscan-changes) | Changes grouped by record and version. |
| What were the latest edits across records? | [Update history](#getscan-update-history) | Newest-first pages of revisions. |
| How can a client catch up and stay current? | [Updates](updates.md) | Chronological updates and a synchronization checkpoint. |

Use the [query overview](../query.md) to choose a write boundary.

## Get/Scan Changes

Use [`GetChangesRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/GetChangesRequest.kt)
and [`ScanChangesRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/ScanChangesRequest.kt)
to fetch versioned changes as stored in the data store, grouped per object.

A [`ChangesResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ChangesResponse.kt)
contains a list of `DataObjectVersionedChange` entries with the object `key`, optional `sortingKey` (for index scans),
and a list of `VersionedChanges` items. Each `VersionedChanges` contains a `version` and a list of field-level changes
at that version (for example: `ObjectCreate`, `Change`, `ObjectDelete`).

- The default `maxVersions` is 1. Enable `keepAllVersions` to request more than one version or use a historical cutoff.
- For complete retained history, request more than one version and make sure
  the version limit covers the requested window. Replay then retains the
  original fields at creation as well as their later revisions.
- Aggregations are not supported for changes requests.
- For `ScanChanges`, filters cannot use mutable (non-final or non-required) properties. Ordering is allowed only on the
  primary key order or on required, final properties. These checks include enclosing
  properties and the underlying fields of named search indexes, including normalized
  or split fields. A final child of an optional or mutable parent is not immutable.

### Inspect a known record

Use the key and version returned by a successful add. In this example, `Person`
has `firstName` and `lastName` string fields. The store retains all versions and
`added` is the `AddSuccess` for the person you edited. Run the calls inside the
store's `use` block after the edit.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scanChanges

val revisions = execute(
    Person.getChanges(
        added.key,
        select = Person.select { +firstName; +lastName },
        fromVersion = added.version,
        maxVersions = 100u,
        filterSoftDeleted = false,
    )
)
for (revision in revisions.changes.single().changes) {
    println(revision.version)
}
```

With a creation followed by one change of surname, the loop prints two version
numbers. An unchanged field contributes no new value at the second revision.
To read the complete record at either point, pass the version to `Person.get`.

### Scan changes for a range of keys

```kotlin
val page = execute(
    Person.scanChanges(
        startKey = added.key,
        includeStart = true,
        select = Person.select { +firstName; +lastName },
        limit = 50u,
        fromVersion = added.version,
        maxVersions = 100u,
        filterSoftDeleted = false,
    )
)
```

The scan starts at the specified key and continues in key order. The limit
bounds the number of records. A single record can contribute multiple revisions.
For the most recent 50 revisions across the whole model, use `scanUpdateHistory`.

## Get/Scan Update History

Use `getUpdateHistory(key, ...)` for one known record and `scanUpdateHistory(...)`
for historical updates across a model. Both return an `UpdatesResponse` with
newest-first `AdditionUpdate`, `ChangeUpdate`, or `RemovalUpdate` entries. A record
may occur more than once. These finite queries end at the last page and omit the `OrderedKeysUpdate` header.

`limit` counts matching `(key, version)` entries. All selected changes at one record version are returned together.
Both requests require `keepAllVersions` and a ready `keepUpdateHistoryIndex`.
Without a field projection, an accepted replicated revision with no field
changes appears as a `ChangeUpdate` with an empty change list.
The get request selects one key before materializing record data. Lookup work
depends on the engine. For example, [RocksDB](../../../store/rocksdb/documentation/history-and-transactions.md#revision-paging)
can find candidates by record key and verify them in the model-wide index.
The API makes no constant-time lookup guarantee.

For the same person, enable `keepUpdateHistoryIndex = true` when opening a fresh
versioned store. Inside the same `use` block, page through the results as follows.

```kotlin
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scanUpdateHistory

val query = Person.getUpdateHistory(
    added.key,
    limit = 25u,
    filterSoftDeleted = false
)
val firstPage = execute(query)
val secondPage = firstPage.nextCursor?.let { cursor ->
    execute(query.copy(cursor = cursor))
}

val scanQuery = Person.scanUpdateHistory(limit = 25u)
val firstScanPage = execute(scanQuery)
val secondScanPage = firstScanPage.nextCursor?.let { cursor ->
    execute(scanQuery.copy(cursor = cursor))
}
```

`fromVersion` and `toVersion` are inclusive event-version bounds and must satisfy
`fromVersion <= toVersion` when an upper bound is supplied. Filters are
applied at each event's version. `select` limits the returned fields. Events with
no selected changes are omitted, while creation and deletion events remain
meaningful. Use `filterSoftDeleted = false` to include soft-delete transitions
and revisions whose record is soft-deleted at that version.

Forward `nextCursor` unchanged with the same request. A cursor binds the model,
record key for get requests, selection, filters, and version bounds. The page
size may change. Continuation is exclusive by version and then ascending record
key, so records sharing a version are neither skipped nor repeated. The cursor
also retains the first page's version ceiling, excluding later higher-version
writes. `nextCursor == null` means no more matching entries were found; lookahead
checks one additional matching entry before returning a cursor.

### Stream revisions

Use `historyEntries` to read individual events or `historyPages` to keep
the page boundaries. Both follow the cursor for you.

```kotlin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import maryk.datastore.shared.historyEntries
import maryk.datastore.shared.historyPages
import maryk.datastore.shared.revisionVersions

val recent = historyEntries(query).take(10).toList()
val versions = revisionVersions(Person, added.key, filterSoftDeleted = false)
    .take(10).toList()
historyPages(scanQuery).collect { page -> println(page.updates.size) }
```

Each collection starts at the supplied cursor. Stopping collection prevents
the next page request. Use `historyPages` for resumable page boundaries and
`historyEntries` to consume individual events. Event positions remain relative
to the source page. Both helpers accept either history request and support
`verified = true` on stores with local index verification.
Verification runs on every page and can be expensive.

`revisionVersions` reads one key's event versions newest first, with the
same bounds and deletion rules as `getUpdateHistory`. It reads complete
events because a field projection could omit revisions. Use a Get with
`toVersion` when you need the record's state at a particular revision.

A cursor does not retain erased history or isolate later imports of older
versions. Hard deletion can remove earlier values permanently. Where a retained
hard-delete marker exists, an unfiltered query can return its `RemovalUpdate`;
filters requiring erased values cannot be evaluated in persistent stores.
Memory can evaluate hard-delete filters against its archived pre-delete values.

### Read the selected state after each event

Use `historyStates` for a revision list that needs all selected fields,
including those unchanged by the edit. The original event, key and event
version stay available alongside the state.

```kotlin
import maryk.datastore.shared.historyStates

val revisions = historyStates(query, batchSize = 50u).take(10).toList()
for (revision in revisions) {
    val row = revision.state
    println(revision.version to row?.isDeleted)
}
```

The history request determines which events appear. A creation already
contains the selected values. A retained hard deletion gives a `null`
state. Use `filterSoftDeleted = false` on the history request to include
soft-deleted rows with `isDeleted = true`.

Adjacent changes at the same version on one page share a projected Get
for up to `batchSize` keys (default 100). Distinct change versions still
need separate Gets. Stopping collection prevents later batches and pages.
These reads use retained history. If a changed record disappears before
its Get or the returned revision differs from the event's revision, the
helper throws `RequestException`. With `verified = true`,
verification applies to history pages. The follow-up Gets are ordinary
historical reads.
