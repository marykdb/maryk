# Reading and writing records

Use the [query overview](../query.md) to choose a request and a write boundary.

Build filters, projections, orders, aggregations, and changes from the fields of
the request model. Field numbers are local to each model. For example, filtering
books by a shelf description requires following a declared reference from the
book to the shelf. The same rule applies to changes sent through `processUpdate`: each named field must belong to the model reached at that point in its path.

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

With [`AddRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/AddRequest.kt), objects can be
added to a store. When applied, it will deliver an [`AddResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/AddResponse.kt)
with a status on each object added.

**Example:**

Kotlin:

```kotlin
val addRequest = Person.add(
    Person.create {
        firstName with "Jurriaan"
        lastName with "Mous"
    },
    Person.create {
        firstName with "John"
        lastName with "Smith"
    }
)
```

## Change

With [`ChangeRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/ChangeRequest.kt), objects can be
modified in a store. When applied, it will deliver an [`ChangeResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ChangeResponse.kt)
with a status on each change.

Refer to [property operations](../properties/operations.md) to see how to apply
changes to properties.

`Values.toChanges()` preserves empty embedded values as well as populated ones.
For creation replay, `RootDataModel.fromChanges(context, changes)` reconstructs
missing embedded and map parents from the explicit references, in operation
order, without inserting defaults or allocating incrementing-map keys. Ordinary
`Values.change` and local mutation requests still require their parent values
to exist before a child can be changed.

**Example:**

```kotlin
val person1Key // Key of person 1 to change
val person2Key // Key of person 2 to change

val changeRequest = Person.change(
    person1Key.change(
        Check(Person.ref { firstName } with "Jane"),
        Change(Person.ref { lastName } with "Doe")
    ),
    person2Key.change(
        Change(Person.ref { lastName } with "Smith")
    )
)
```

Simplify references with Kotlin `run{}`:

```kotlin
val person1Key // Key of person 1 to change
val person2Key // Key of person 2 to change

val changeRequest = Person.run {
    change(
        person1Key.change(
            Check(ref { firstName } with "Jane"),
            Change(ref { lastName } with "Doe")
        ),
        person2Key.change(
            Change(ref { lastName } with "Smith")
        )
    )
}
```

A whole list, set or map can be replaced with `Change(ref with replacement)`.
An empty replacement keeps the property present; a nullable `ref with null` removes
it when allowed by the definition. `Check(ref with expectedCollection)` compares
the complete collection, including an empty one. Checks see changes preceding them
in the same ordered change request; a failing check rolls back that record's changes.
These values also survive atomic request receipts, transaction journals and Remote
transport. Use collection operations when changing individual members.

## Delete

With [`DeleteRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/DeleteRequest.kt),
objects can be deleted from a store. The objects can be deleted by passing
a list of object [`keys`](../key.md). Objects can either be hard or soft deleted.
With a hard delete, the data is permanently removed; with a soft delete (the default), it remains in the store but is
not viewable unless specifically requested.
When applied, it will deliver an [`DeleteResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/DeleteResponse.kt)
with a status on each deletion.

**Example:**

```kotlin
val person1Key // Key of person 1 to change
val person2Key // Key of person 2 to change

val deleteRequest = Person.delete(
    person1Key,
    person2Key,
    hardDelete = true
)
```

## Get

With [`GetRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/GetRequest.kt),
multiple specific objects can be queried by their [key](../key.md).
To select a subset of values in the query, use `select` with a [graph](../reference-graphs.md).
It is possible to filter the results with [filters](../filters.md) or include soft-deleted results by
passing `filterSoftDeleted=false`.

Results retain request order, including repeated keys. A live get subscription
updates every occurrence independently. Removing a key removes all its occurrences;
if it later matches again, its entries return to their original requested positions.

You can also view the objects at a certain version with `toVersion`
if the store supports viewing past versions.

When applied, it will deliver an [`ValuesResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ValuesResponse.kt)
with a list of [`ValuesWithMetaData`](../../src/commonMain/kotlin/maryk/core/query/ValuesWithMetaData.kt)
containing the `key`, `object`, `firstVersion`, `lastVersion`, and `isDeleted`.

On current Get and Scan requests, `lastVersion` identifies the whole record
revision even when `select` limits the returned fields. Use it for a guarded
write after reading a projection. In a live Get or Scan, an edit that changes
only unselected fields can send a `ChangeUpdate` with an empty `changes` list.
Apply it to advance the cached row's `lastVersion`.

**Example:**

```kotlin
val person1Key // Key of person 1 to change
val person2Key // Key of person 2 to change

val getRequest = Person.get(
    person1Key,
    person2Key
)
```

With all parameters:

```kotlin
val person1Key // Key of person 1 to change
val person2Key // Key of person 2 to change

val getRequest = Person.run {
    get(
        person1Key,
        person2Key,
        where = And(
            Equals(ref { firstName } with "Clark"),
            Exists(ref { lastName })
        ),
        toVersion = 2uL,
        filterSoftDeleted = false
    )
}
```

## Scan

With [`ScanRequest`](../../src/commonMain/kotlin/maryk/core/query/requests/ScanRequest.kt),
multiple objects can be queried by passing a `startKey` to scan from and filters on key parts to end it.
To select a subset of values in the query, use `select` with a [graph](../reference-graphs.md).
It is possible to filter the results with [filters](../filters.md), order, or limit the results (default= 100).
You can also include soft-deleted results by passing `filterSoftDeleted=false`.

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

Additionally, you can view the objects at a certain version with `toVersion` if the store supports historical views.

When applied, it will deliver an [`ValuesResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/ValuesResponse.kt)
with a list of [`ValuesWithMetaData`](../../src/commonMain/kotlin/maryk/core/query/ValuesWithMetaData.kt)
containing the `key`, `object`, `firstVersion`, `lastVersion`, and `isDeleted`.

An inclusive range bound on a composite-index part includes matching records
with later index parts. Later predicates are checked on their actual parts rather
than appended to the range boundary. This also preserves strict string comparisons:
`GreaterThan("Jan")` includes `"Janne"`, while `LessThanEquals("Jan")` excludes it.
These rules apply in either direction and to retained historical index reads.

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
With a stable snapshot, paging reconstructs the same ordered result as a single
scan. Use a fixed `toVersion` on historical stores when writes may occur between
pages.
Live scans retain this rule as records change: a row whose first eligible entry
falls before the cursor stays excluded even if it has another entry after it.
The cursor record itself remains excluded if its index values later move.
Aggregations apply to the current page; combine page results in the application
when a total across every page is needed.

```kotlin
val firstPage = dataStore.execute(Logs.scan(order = Logs.ref { timeStamp }, limit = 50u))
val secondPage = firstPage.nextCursor?.let { cursor ->
    dataStore.execute(Logs.scan(order = Logs.ref { timeStamp }, limit = 50u, cursor = cursor))
}
```

```kotlin
val timedKey // Key starting at a certain time

val scanRequest = Logs.scan(
    startKey = timedKey
)
```

With all parameters:

```kotlin
val timedKey // Key starting at a certain time

val scanRequest = Logs.run {
    scan(
        startKey = timedKey,
        where = GreaterThanEquals(
            ref { severity } with Severity.ERROR
        ),
        order = ref { timeStamp }.descending(),
        filterSoftDeleted = false,
        limit = 50,
        toVersion = 2uL
    )
}
```
