# Reading and writing records

Use the [query overview](../query.md) to choose a request and a write boundary.

Build filters, projections, orders, aggregations, and changes from the fields of
the request model. Field numbers are local to each model. For example, filtering
books by a shelf description requires following a declared reference from the
book to the shelf. The same rule applies to changes sent through `processUpdate`: each named field must belong to the model reached at that point in its path.

## Looking up a composite key

Use `keyFrom` when you know the [key components](../key.md) but only have
part of the record. Suppose an event key combines the owner, the immutable
type of `item` and the record ID. You can look up a note without constructing
its payload.

```kotlin
import maryk.core.models.keyFrom
import maryk.core.query.pairs.with
import maryk.core.query.requests.get

val key = Event.keyFrom(
    Event.owner.ref() with ownerKey,
    Event.item.typeRef() with EventType.Note,
    Event.id.ref() with recordId,
)
val response = dataStore.execute(Event.get(key))
```

Provide each source reference once, in any order. Maryk applies the model's
component order and encoders. Missing, extra and duplicate inputs fail.
If any component is a generated UUID, keep the full key returned by Add.

## Reading alongside writes

On RocksDB and FoundationDB, an ordinary Get or Scan can open its own committed
read view while a write is in progress, even on the same model. This also applies
to projections, filters through references, index scans and one-shot change and
update queries. A latest-state read that starts after a successful write sees
that commit or a later state. Historical reads apply their requested cutoff
within the committed view. Await the write response and check its status when
the read depends on it. A write submitted from another coroutine can still be in progress when
the read finishes.

Each request gets its own view. A later page may see subsequent commits.
Use a historical cutoff for historical paging and a transaction when several
reads and writes must agree across records or models. Live queries establish a
separate boundary between the initial result and subsequent updates.

## Add

Create an [`AddRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/AddRequest.kt)
with one or more objects. The [`AddResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/AddResponse.kt)
contains one status per input. An ordinary request can partially succeed.
Keep the key and version for each successful add so you can read or change it later.

The examples below assume a `Person` model with two string fields and an open
`dataStore`. Put the imports at the top of the file and run the calls in a coroutine.

```kotlin
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.responses.requireAllSuccessful

val addRequest = Person.add(
    Person.create {
        firstName with "Jane"
        lastName with "Doe"
    },
    Person.create {
        firstName with "John"
        lastName with "Jones"
    }
)
val (jane, john) = dataStore.execute(addRequest).requireAllSuccessful()
```

Add, Change and Delete responses have the same helpers in
`maryk.core.query.responses`. Use `requireSingleSuccess()` for exactly one
status or `requireAllSuccessful()` for a batch. Both return typed successes
and throw `WriteFailedException` on rejection. A wrong status count for
`requireSingleSuccess()` is an `IllegalStateException`.

When partial success matters, inspect `response.successes` and
`response.failures` directly. Each failure holds the original status and
its zero-based input index. The exception exposes the same failures.
Successful operations remain committed, so avoid retrying a whole batch
because one input failed.

## Change

Use a [`ChangeRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/ChangeRequest.kt)
to modify stored values. The [`ChangeResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ChangeResponse.kt)
reports the status of each record mutation.

Refer to [property operations](../properties/operations.md) to see how to apply
changes to properties.

`Values.toChanges()` preserves empty embedded values as well as populated ones.
For creation replay, `RootDataModel.fromChanges(context, changes)` reconstructs
missing embedded and map parents from the explicit references, in operation
order, without inserting defaults or allocating incrementing-map keys. Ordinary
`Values.change` and local mutation requests still require their parent values
to exist before a child can be changed.

Use the keys returned by the add. `Check` tests a field value, while
`lastVersion` guards against any intervening revision of that record.

```kotlin
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.change
import maryk.core.query.requests.change
import maryk.core.query.responses.statuses.ChangeSuccess

val changeRequest = Person.change(
    jane.key.change(
        Check(Person.ref { firstName } with "Jane"),
        Change(Person.ref { lastName } with "Lee"),
        lastVersion = jane.version,
    ),
    john.key.change(
        Change(Person.ref { lastName } with "Smith"),
        lastVersion = john.version,
    )
)
val results = dataStore.execute(changeRequest).statuses
check(results.all { it is ChangeSuccess }) { "Change results: $results" }
```

These checks stop the example on failure. In an application, handle each
status separately. A failure on John's record leaves a successful change to
Jane's record in place. Use an [atomic request](atomic.md) if both names must
change together.

A whole list, set or map can be replaced with `Change(ref with replacement)`.
An empty replacement keeps the property present; a nullable `ref with null` removes
it when allowed by the definition. `Check(ref with expectedCollection)` compares
the complete collection, including an empty one. Checks see changes preceding them
in the same ordered change request; a failing check rolls back that record's changes.
These values also survive atomic request receipts, transaction journals and Remote
transport. Use collection operations when changing individual members.

### Guard a change from a projected read

Use the row's key and whole-record version to build a single-record request.
Only the operations you pass are written. A projection may omit fields that
would be lost if you replaced their entire parent.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.query.requests.changeIfCurrent
import maryk.core.query.responses.statuses.ValidationFail
import maryk.datastore.shared.getOrNull

val names = Person.select { +lastName }
val row = requireNotNull(dataStore.getOrNull(Person, personKey, select = names))
val edit = row.changeIfCurrent(Change(Person.ref { lastName } with "Lee"))
val status = dataStore.execute(edit).statuses.single()
if (status is ValidationFail) {
    val mismatch = status.versionMismatch
    if (mismatch != null) {
        println("Read ${mismatch.expectedVersion}, found ${mismatch.actualVersion}")
    }
}
```

Change and Delete report a stale guard as a `ValidationFail` with optional
`versionMismatch` details. A failed Change still carries an object-level
`InvalidValueException` with the original prefix
`Version of object was different than given:`. Use the typed versions in new
code. Older peers and unrelated validation failures may
omit them. A missing record has its own `DoesNotExist` status. Review the
latest record before deciding whether to reapply an edit. Transaction
conflicts have separate [retry semantics](transactions.md#retries-and-commit-recovery).

### Compare a projection across revisions

Keep the exact whole-record `lastVersion` returned when the editor opened.
If other properties can change independently, compare the selected values
before constructing a guarded write.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.query.requests.changeIfCurrent
import maryk.datastore.shared.getIfUnchanged

val names = Person.select { +lastName }
val current = dataStore.getIfUnchanged(Person, personKey, originalVersion, names)
if (current != null) {
    val result = dataStore.execute(current.changeIfCurrent(Change(Person.ref { lastName } with "Lee")))
    // Handle a concurrent write after the comparison just like any other stale guard.
    println(result.statuses.single())
}
```

Include all values the edit depends on and write only the intended properties.
A missing or deleted row, a new lifetime, or a baseline that cannot be matched
returns null. The comparison reads the current selection once. If the version
advanced, it needs retained history and reads the original projection directly.
Store failures propagate. A successful comparison does not reserve the row.

- `hasDifferences(model, key, afterVersion, select)` checks for a net difference.
  For example, adding another map key leaves a selected entry unchanged.
- `hasChanges(model, key, afterVersion, select)` also detects a change followed
  by a revert. It walks retained revisions backwards until a difference or the
  baseline, with one projected read per revision. Use
  `getIfUnchanged(..., includeIntermediate = true)` for the same check before a write.

Both predicates return true when the original live revision cannot be matched.
Use an exact record revision, never a global snapshot watermark. Comparisons use
Maryk values, so include edit metadata only when it matters. A changes response
can contain a structural replacement even when the projected values are equal.

### Read generated incrementing-map keys

On a successful change, `success.addedKeys(mapRef)` returns the typed keys for
that exact map path in append order, including repeated appends. It returns an
empty list when the change did not append to that map. Use
`success.singleAddedKey(mapRef)` when exactly one key is expected. Inside a
transaction, use the [committed response](transactions.md#tracked-writes) for
durable keys and versions.

## Delete

Pass one or more [keys](../key.md) to
[`delete`](../../src/commonMain/kotlin/maryk/core/query/requests/DeleteRequest.kt).
Check each status in the [`DeleteResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/DeleteResponse.kt).
Soft deletion is the default. A subsequent `get` with `filterSoftDeleted = false`
can still retrieve the record.

To delete only the revision you read, pass a single key and its `lastVersion`.
If another writer changed the record, review the new revision before retrying.

```kotlin
import maryk.core.query.requests.deleteIfCurrent
import maryk.datastore.shared.getOrNull

val person = dataStore.getOrNull(Person, personKey)
if (person != null) {
    val status = dataStore.execute(person.deleteIfCurrent()).statuses.single()
    // Handle the status before updating the local view.
}
```

Use `hardDelete = true` only when you can discard the record's history.
Persistent stores erase earlier values even with `keepAllVersions` enabled.
Memory retains an archive for historical queries during its lifetime. Test
recovery against the persistent store you deploy.

## Get

With [`GetRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/GetRequest.kt),
multiple specific objects can be queried by their [key](../key.md).
Use `Model.select { ... }` to build a [field selection](../field-selections.md) for a subset of the fields.
It is possible to filter the results with [filters](../filters.md) or include soft-deleted results by
passing `filterSoftDeleted=false`.

Results retain request order, including repeated keys. A live get subscription
updates every occurrence independently. Removing a key removes all its occurrences;
if it later matches again, its entries return to their original requested positions.

You can also view the objects at a certain version with `toVersion`
if the store supports viewing past versions.

The [`ValuesResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ValuesResponse.kt)
contains a list of [records](../../src/commonMain/kotlin/maryk/core/query/ValuesWithMetaData.kt)
with `key`, `values`, `firstVersion`, `lastVersion`, and `isDeleted`.

Use `getOrNull` for one record, `getByKeys` for a lookup map, and `getAligned`
to preserve a position for every key, including missing and filtered records.
All three helpers propagate
request errors and accept `select`, `where`, `toVersion` and `filterSoftDeleted`.

```kotlin
import maryk.datastore.shared.getAligned
import maryk.datastore.shared.getByKeys
import maryk.datastore.shared.getMetadataByKeys
import maryk.datastore.shared.getOrNull

val janeRow = dataStore.getOrNull(Person, jane.key)
val requested = listOf(jane.key, missingKey, jane.key)
val people = dataStore.getByKeys(Person, requested, batchSize = 500u)
val janeByKey = people[jane.key]
val versions = dataStore.getMetadataByKeys(Person, requested, batchSize = 500u)
val janeVersion = versions[jane.key]?.lastVersion
val rows = dataStore.getAligned(Person, requested, batchSize = 500u)
// [Jane's row, null, Jane's row] when only missingKey is absent.
```

`getByKeys` returns one entry per visible key in first-requested order.
Missing and filtered keys are absent from the map. Use `getMetadataByKeys`
for the same key order and visibility when you only need versions and deletion
flags. It selects no properties and retains only metadata between batches.
All three batch helpers read each distinct key once. Repeated positions in
`getAligned` have independent copies of built-in collections and embedded
values. Each batch is an ordinary
Get with its own read view. The default batch size is the Get request limit.
Choose a smaller `batchSize` for large records or transport limits.

Use `getOrThrow(Person, key)` when the caller requires a visible record.
It throws `RecordNotFoundException` for a missing or filtered row and lets
store errors propagate. `exists(Person, key)` and `getMetadata(Person, key)`
select no properties. The latter returns the key, first and last versions
and deletion flag, or `null`. These helpers respect `where`, `toVersion`
and `filterSoftDeleted`. An existence check and a later write can race.
Use a guard or transaction when the write depends on the check.

On current Get and Scan requests, `lastVersion` identifies the whole record
revision even when `select` limits the returned fields. Use it for a guarded
write after reading a projection. In a live Get or Scan, an edit that changes
only unselected fields can send a `ChangeUpdate` with an empty `changes` list.
Apply it to advance the cached row's `lastVersion`.

For example, to read two keys at a retained revision and include soft-deleted
records that match the filter, pass the revision as `toVersion`.

```kotlin
val getRequest = Person.run {
    get(
        person1Key,
        person2Key,
        where = And(
            Equals(ref { firstName } with "Clark"),
            Exists(ref { lastName })
        ),
        toVersion = savedVersion,
        filterSoftDeleted = false
    )
}
```

## Scan

Use [`ScanRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/ScanRequest.kt)
to read an ordered page of records. The default limit is 100. Use `where` with
[filters](../filters.md) to choose rows and `select` with a [field selection](../field-selections.md)
to choose fields. The [`ValuesResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ValuesResponse.kt)
contains a list of [records](../../src/commonMain/kotlin/maryk/core/query/ValuesWithMetaData.kt)
with `key`, `values`, `firstVersion`, `lastVersion`, and `isDeleted`.

### Ordering within a group

Suppose `Person` has an index on `(team, surname, firstName)`. Fixing `team` with
`Equals` lets Maryk use this index to order by `surname` alone. A direct index
on the requested property still takes precedence for a single-field order.
The following query includes both `Jan` and `Janne` in the selected team.

```kotlin
fun page(cursor: ScanCursor? = null) = Person.scan(
    where = And(
        Equals(Person.ref { team } with "Support"),
        Prefix(Person.ref { surname } with "Jan"),
    ),
    order = Person.ref { surname }.ascending(),
    limit = 50u,
    cursor = cursor,
)
val firstPage = dataStore.execute(page())
val secondPage = firstPage.nextCursor?.let { cursor ->
    dataStore.execute(page(cursor))
}
```

An inclusive range bound on a composite-index part includes matching records
with later index parts. Maryk checks later predicates on their own fields.
`GreaterThan("Jan")` includes `"Janne"`, while `LessThanEquals("Jan")` excludes it.
These rules apply in either direction and to retained historical index reads.

### Including soft-deleted records

Pass `filterSoftDeleted = false` to include soft-deleted records.

Deleted-inclusive scans use primary-key table order, since deleted records no
longer own current unique or secondary-index entries and several deleted records
can retain the same unique value. Set `allowTableScan=true` when the primary-key
filter does not meet the model's minimum scan range. Explicit secondary-index
ordering with `filterSoftDeleted=false` is rejected rather than returning an
incomplete page. Normal scans that filter deleted records retain indexed ordering.

On RocksDB, FoundationDB and IndexedDB, a primary-key-ordered scan with
`allowTableScan=true` falls back to primary records if its unique-value lookup
finds no indexed owner. This applies to current and historical queries. A
lookup for a value that does not exist can therefore read the permitted table
range.

### Continuing a scan

A full page can have a cursor even when the next page is empty. Continue until
`nextCursor` is null. Each page opens a new read view. To read retained history
at one cutoff, pass the same `toVersion` on every page. A hard delete on a
persistent store erases that record's history even for earlier cutoffs.

For pagination, pass `response.nextCursor` unchanged into the next scan. The opaque,
versioned cursor stores both the primary key and the effective ordering boundary, so
index pagination does not need to re-read the boundary record. It is bound to the
model and query; changing the filter, order, selection, or historical version rejects
the cursor. `startKey` remains supported for direct boundaries and legacy clients,
but cannot be combined with `cursor`. On RocksDB and FoundationDB, a historical
index scan with a `startKey` can recover the boundary from the retained index if
the boundary record's indexed fields are unreadable. If the historical index
also lacks a usable boundary, the scan reports a storage error.
The cursor also carries a fingerprint of the root-key and secondary-index storage
layouts. A cursor created before a key or secondary-index layout change is rejected
even when the model name and query are unchanged; start a fresh scan after the
storage-layout migration. Changes to validation, defaults, or unindexed properties
remain compatible.
When upgrading from 0.14, restart filtered or explicitly ordered scans at their first page.
Their cursor fingerprints changed with the planner corrections. Unfiltered scans in
default primary-key order can continue with their existing cursors.
On models with multiple secondary indexes, restart secondary-index scans when
upgrading from a release that did not fingerprint index declaration order. Restart
these scans after reordering index declarations as well. When several indexes
satisfy a query, their declaration order can determine which index supplies the
page boundary.
For multi-entry indexes, cursor paging emits each record once through its first
eligible entry in the requested direction. A scan that starts from an explicit
`startKey` keeps that original index boundary and its inclusivity in each new
cursor. Later pages select the record's first eligible entry within that original
window before applying the last emitted entry as the page boundary. Restart
in-progress multi-entry scans that began with `startKey` on an older version,
since their cursor does not carry the original window.
In a live scan, a row whose first eligible entry
falls before the cursor stays excluded even if it has another entry after it.
The cursor record itself remains excluded if its index values later move.

Aggregations cover the current page. For an overall average, add each page's
sum and count of present values, then divide the combined sum by the combined
count if it is nonzero. Averaging page averages gives unequal-sized pages the
same weight.

### Stream a finite scan

```kotlin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import maryk.datastore.shared.scanPages
import maryk.datastore.shared.scanRows

val request = page()
val firstHundred = dataStore.scanRows(request).take(100).toList()
dataStore.scanPages(request).collect { response ->
    println(response.values.size)
}
```

Each collection starts a new traversal at the supplied start or cursor.
`request.limit` is the page size. Collection stops at the end or when the
consumer stops, without opening a subscription or fetching ahead. Page flows
include the final response even if it is empty. The query keeps its original
filter, projection, order and cutoff. A cursor does not pin a read view.

### Find the first match or stream keys

```kotlin
import maryk.datastore.shared.hasAny
import maryk.datastore.shared.scanFirstOrNull
import maryk.datastore.shared.scanKeys

val match = dataStore.scanFirstOrNull(request)
val found = dataStore.hasAny(request)
val keys = dataStore.scanKeys(request).take(100).toList()
```

The first two calls issue one scan with a limit of one. `scanFirstOrNull`
keeps the selection. `scanKeys` follows cursors in scan order, using the
request limit as its page size. Both `scanKeys` and `hasAny` skip projected
values and aggregations on fresh scans. A supplied cursor binds the original
projection and aggregations, so both are preserved when resuming.
The store may still read fields for ordering and filters.

When a lookup should match at most one row, use
`dataStore.scanUniqueOrNull(request)`. It returns `null` for no match and
throws `NonUniqueResultException` on a second match, even if the request
limit is one. The check starts at the supplied key or cursor. It cannot
enforce uniqueness across concurrent writes. Use a unique constraint for that.

### Read several results at one version

```kotlin
import maryk.datastore.shared.readAtSnapshot

val (cutoff, person, first) = dataStore.readAtSnapshot {
    Triple(version, getOrNull(Person, jane.key), scanFirstOrNull(request))
}
```

With `keepAllVersions = true`, the store supplies an exclusive boundary.
For example, a boundary of 101 gives every Get, Scan and history read an
inclusive `toVersion` of 100. A change replayed at 101 stays outside this read.
Pass `readAtSnapshot(toVersion = cutoff)` to resume at the same inclusive
version or to supply one on a store without a watermark provider. A conflicting
request cutoff is rejected. Flows returned from the block retain the cutoff.

Capture once for a group of reads. RocksDB and IndexedDB can amortize
reservations across repeated captures, but the first capture after a write
can still require durable I/O. Boundaries are ordered, not necessarily
consecutive. FoundationDB requires an application-coordinated Maryk cutoff
for historical reads. Its [readAtNativeSnapshot](../../../store/foundationdb/docs/configuration.md#snapshot-lifetime-and-shutdown)
groups short current reads without history or a durable cutoff.
For a short group of current reads requiring commit-time validation, a
[read-only transaction](transactions.md) can instead validate the group at
commit. Handle a conflict before using the results.

Each call reads the retained history available when it runs. The block
holds no engine snapshot or transaction open. Hard deletion, restoration
or replay at earlier versions can change the available history.

### Fill a page with a local predicate

```kotlin
import maryk.datastore.shared.scanMatching

val matches = dataStore.scanMatching(request, limit = 50u, maxExamined = 1_000u) { row ->
    isEligible(row)
}
val resume = matches.nextCursor?.let { request.withPage(it) }
```

The predicate runs on the caller, including with Remote. Maryk counts all
returned candidates examined, including rejections. The first request asks
for up to the larger of 100 rows and the match limit. Later page sizes double
when the predicate is sparse. The query's page size and the remaining budget
always cap these requests. Both limits must be positive. The budget
counts candidates after datastore filtering, so it does not cap index work.
`budgetExhausted` means the match limit was not reached and the candidate
budget stopped the search with a continuation. A cursor can lead to an empty
page. Use it even when the last search returned no matches. This helper has
the same boundaries and transport requirements as `scanPage` below.

If the predicate needs a converted value, `scanMapNotNull` lets you convert
each candidate once and keep the result. Return `null` to skip a candidate.
The same budgets and continuation rules apply to both helpers.

```kotlin
import maryk.datastore.shared.scanMapNotNull

val page = dataStore.scanMapNotNull(request, limit = 50u, maxExamined = 1_000u) { row ->
    val summary = toSummary(row)
    summary.takeIf { it.isVisible }
}
val summaries = page.values
val nextRequest = page.nextCursor?.let { request.withPage(it) }
```

### Continuing after part of a page

Use `scanPage` when an application filter may fill a result halfway through a
candidate page. Count every candidate examined, including any that the filter
rejects. Here `page()` is the scan builder from the ordering example.

```kotlin
import maryk.datastore.shared.ScanPosition
import maryk.datastore.shared.scanPage

val candidates = dataStore.scanPage(page())
val examined = candidates.values.take(3)
val position = candidates.cursorAfter(examined.size)
val next = when (position) {
    ScanPosition.Unchanged -> null // Keep the input position. An empty page has no next cursor.
    ScanPosition.End -> null
    is ScanPosition.Continue -> page(position.cursor)
}
```

Zero consumption always returns `Unchanged`. Check `nextCursor` on an empty
page. A complete nonempty page uses its normal continuation, including the
possible final empty probe. A partial page builds the cursor locally with the
original ordering window. An out-of-range count fails. Use the same retained
`toVersion` for repeatable results across pages.

The opt-in path retains ordering tuples under `maxBoundaryBytes` (up to 1 MiB)
and fails if the budget is exceeded. It excludes aggregations and transaction
scopes. Plain `execute` retains no extra boundaries. Remote requires peer
support.

`candidates.response.dataFetchType` identifies the access path and index.
`candidates.readStats` counts returned rows, main index entries visited before
deduplication and rows prepared for result hydration. RocksDB also counts
qualifiers presented to the result reader and payload bytes decoded for values
and collection sizes. A projection can skip payload decoding while still
walking every qualifier. Counters exclude auxiliary probes, predicate-only
reads and physical IO. Unavailable counters are null, including server-side
work on Remote. The counters contain no keys, predicates or values.

Use `val plan = candidates.explain()` to inspect the executed page without
replanning. `plan.reason` distinguishes a key lookup, requested order,
automatic equality, token, search or spatial selection, and table fallbacks.
`MoreSpecificEquality` means a longer, fully bound index covered the first
eligible equality index. `indexPosition` and `replacedIndexPosition` are
zero-based positions in the model's declared indexes and can be null.
`indexParts` gives the chosen index width. Compare
`plan.readStats.rangeEntriesVisited` with `plan.readStats.returnedRows`
to find scans that discard many candidates. The reason is `Unreported` when
the engine does not supply a decision and the response cannot identify one.
Diagnostics carry no query values and add no fields to the wire format.

Use `dataStore.scanPageWithinBudget(request, maxRangeEntries = 10_000L)`
to cap the main table and index entries examined per local page attempt,
including candidates rejected by filters. The same call is available inside
`readAtSnapshot`. On successful pages, `readStats.rangeEntriesVisited`
reports that count even when no rows matched. Exceeding the limit throws
`ScanRangeLimitExceeded` and returns no partial page. Retry the original
cursor with a higher limit or start a narrower query. This counts logical
range visits, excluding point lookups, prefetch, auxiliary reads and physical
bytes. Remote rejects this operation before submitting a request.
