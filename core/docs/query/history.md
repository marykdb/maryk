# History and revision paging

Use the [query overview](../query.md) to choose a request and a write boundary.

## Get/Scan Changes

Use [`GetChangesRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/GetChangesRequest.kt)
and [`ScanChangesRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/ScanChangesRequest.kt)
to fetch versioned changes as stored in the data store, grouped per object.

Response shape: a [`ChangesResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ChangesResponse.kt)
containing a list of `DataObjectVersionedChange` entries with the object `key`, optional `sortingKey` (for index scans),
and a list of `VersionedChanges` items. Each `VersionedChanges` contains a `version` and a list of field-level changes
at that version (for example: `ObjectCreate`, `Change`, `ObjectDelete`).

Notes:
- Default `maxVersions` is 1; requesting more than 1 version or using `toVersion` requires the store to enable `keepAllVersions`.
- For complete retained history, request more than one version and make sure
  the version limit covers the requested window. Replay then retains the
  original fields at creation as well as their later revisions.
- Aggregations are not supported for changes requests.
- For `ScanChanges`, filters cannot use mutable (non-final or non-required) properties. Ordering is allowed only on the
  primary key order or on required, final properties. These checks include enclosing
  properties and the underlying fields of named search indexes, including normalized
  or split fields. A final child of an optional or mutable parent is not immutable.

**Get changes with all parameters:**

```kotlin
val person1Key // Key representing person 1.
val person2Key // Key representing person 2.

val getRequest = Person.run {
    getChanges(
        person1Key,
        person2Key,
        select = graph { listOf(firstName, lastName) },
        where = And(
            Equals(ref { firstName } with "Clark"),
            Exists(ref { lastName })
        ),
        fromVersion = 1000uL,
        toVersion = 2000uL,
        maxVersions = 100u,
        filterSoftDeleted = false
    )
}
```

**Scan changes with all parameters:**

```kotlin
val timedKey // Key that indicates the starting point for scanning.

val scanRequest = Logs.scanChanges(
    startKey = timedKey,
    select = graph { listOf(timeStamp, severity, message) },
    where = GreaterThanEquals(Logs.ref { severity } with Severity.ERROR),
    order = ref { timeStamp }.descending(),
    limit = 50u,
    includeStart = true,
    fromVersion = 1000uL,
    toVersion = 2000uL,
    maxVersions = 100u,
    filterSoftDeleted = false
)
```

## Get/Scan Update History

Use `getUpdateHistory(key, ...)` for one known record and `scanUpdateHistory(...)`
for historical updates across a model. Both return an `UpdatesResponse` with
newest-first `AdditionUpdate`, `ChangeUpdate`, or `RemovalUpdate` entries. A record
may occur more than once. These are finite history queries, not live flows, and do
not include an `OrderedKeysUpdate` header.

`limit` counts matching `(key, version)` entries, rather than records or property
versions. All selected changes at one record version are returned together.
Both requests require `keepAllVersions` and a ready `keepUpdateHistoryIndex`.
Without a field projection, an accepted replicated revision with no field
changes appears as a `ChangeUpdate` with an empty change list.
The get request filters the key before materializing record data. Current engines
use the existing model-wide history index, so this does not promise a separate
record-key index lookup or constant scan work.

```kotlin
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scanUpdateHistory

val query = Person.getUpdateHistory(
    personKey,
    limit = 25u,
    filterSoftDeleted = false
)
val firstPage = store.execute(query)
val secondPage = firstPage.nextCursor?.let { cursor ->
    store.execute(query.copy(cursor = cursor))
}

val scanQuery = Person.scanUpdateHistory(limit = 25u)
val firstScanPage = store.execute(scanQuery)
val secondScanPage = firstScanPage.nextCursor?.let { cursor ->
    store.execute(scanQuery.copy(cursor = cursor))
}
```

`fromVersion` and `toVersion` are inclusive event-version bounds and must satisfy
`fromVersion <= toVersion` when an upper bound is supplied. Filters are
applied at each event's version; `select` limits the returned fields. Events with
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

```kotlin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import maryk.datastore.shared.historyEntries
import maryk.datastore.shared.historyPages
import maryk.datastore.shared.revisionVersions

val recent = store.historyEntries(query).take(10).toList()
val versions = store.revisionVersions(Person, personKey, filterSoftDeleted = false)
    .take(10).toList()
store.historyPages(scanQuery).collect { page -> println(page.updates.size) }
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

val revisions = store.historyStates(query, batchSize = 50u).take(10).toList()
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
