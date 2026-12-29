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
[field selection](field-selections.md) limits each row to the fields the
list displays. The store still returns the key and whole-record version.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.query.requests.scan

val names = Person.select { +lastName }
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

### Select fields without generating records

Import `maryk.core.query.dsl.*` to use the properties already declared on a
classic model. Reuse the resulting [field selection](field-selections.md)
for both `get` and `scan`. No additional declarations are needed on the model.

```kotlin
import maryk.core.query.dsl.*
import maryk.core.query.requests.scan

val fields = Product.select {
    +name
    +price
    details.select { +label }
}
val request = Product.scan(
    select = fields,
    where = Product.price gt 2.0,
    order = Product.name.ascending()
)
```

Use `row[Product.price]` for a nullable value. A null result alone cannot
distinguish an omitted field from an absent value. Keep the selection when
that distinction matters. The scalar shortcuts are `eq`, `lt`, `gt`,
`ascending()` and `descending()`. Existing filters and orders still apply.

For a map of editions containing a map of translations, use a key to select
one entry or `each` to project all entries. A multi-type takes a case from
its own definition. Each nested block must select at least one field.

```kotlin
val summary = Catalog.select {
    +title
    editions[1u] { translations["nl"] { +label; +note } }
    content[ContentKind.Full] { caption[Language.NL] { +label } }
}
val labels = Catalog.select { editions.each { translations.each { +label } } }
val dutchLabel = Catalog.ref {
    editions[1u].field { translations["nl"].field { label } }
}
```

### Bind a scalar path to its root

Import `maryk.core.query.dsl.*` for the typed overloads. A `ModelRef<Product, Double>`
keeps both types when passed to another function. Define it once and reuse
it in a projection, predicate, order or row lookup.

```kotlin
val cost = Product.path { price }
val productName = Product.path { name }
val detailLabel = Product.path { details.path { label } }
val request = Product.scan(
    select = Product.select { +productName; +cost; +detailLabel },
    where = (cost gt 2.0) and (cost lte 10.0),
    order = cost.descending() then productName.ascending()
)
val one = Product.get(key, select = cost)
val amount: Double? = row[cost]
```

A path through a keyed map, incrementing map or embedded multi-type case
has the same root as its parent. Each step checks the selected child model.

```kotlin
val dutch = Catalog.path {
    editions[1u] { translations["nl"] { label } }
}
val captionLabel = Catalog.path {
    content[ContentKind.Full] { caption[Language.NL] { label } }
}
val query = Catalog.scan(
    select = Catalog.select { +dutch; +captionLabel },
    where = dutch eq "Titel",
    order = dutch.ascending()
)
```

The compiler rejects a bound path, predicate or order from a different
root. It checks key, case and scalar types. When binding a path, Maryk
also checks the identity of each selected property. An explicitly qualified
foreign property such as `Product.path { Other.price }` can compile because
classic delegates do not encode their owner. It fails when the path is built.

Use `eq`, `gt`, `gte`, `lt`, `lte`, `exists()`, `and`, `or` and `!` on bound
expressions. Query type checking does not guarantee a matching database
index. Native `ref`, filters, orders and graphs remain available. Unwrapping
`cost.reference` for the native API leaves the model-bound checks behind.

### Declare a non-null scalar once

With `maryk.core.query.dsl.*` imported, append `.required()` to a required
scalar delegate to keep its owner and non-null type in Kotlin.

```kotlin
object Product : RootDataModel<Product>() {
    val price by number(1u, type = Float64).required()
    val note by string(2u, required = false)
}

val amount: Double = row[Product.price]
val note: String? = row[Product.note]
val cost = Product.price.path()
val request = Product.scan(select = cost, where = cost gt 2.0, order = cost.ascending())
val selected: Double = request.project(row)[Product.price]
```

The marker checks the definition once when the model registers the field.
Combining `required = false` with `.required()` fails at registration.
Kotlin rejects writing null with `price with null` and reading the price
from a different model. A raw partial row can still lack the field.
Use `request.project(row).read(cost)` to check selection before indexing.

Use `price.ref()` for native references and `price.property` for APIs
that require the original definition wrapper, including manual graph lists.
The marker preserves the field number, constraints, storage and default.
It works on scalar value delegates. A marked leaf also makes
`translations.all { label }` return non-null values for existing entries.
A specific map key, optional parent or multi-type branch can still be absent.

For a required embedded model and a required scalar, declare both steps
once. The nested read and the reusable path infer the non-null leaf type.

```kotlin
object Details : DataModel<Details>() {
    val label by string(1u).required()
}

object Product : RootDataModel<Product>() {
    val details by embed(1u, dataModel = { Details }).required()
}

val labelText: String = item { details { label } }
val labelPath = Product.details.path { label }
val selected: String = item[labelPath]
```

Here `item` is a `Values<Product>`. Use `details.property` for operations
that expect the original embedded wrapper. For unmarked properties use
the schema-checked form below. A conditional key or optional parent needs
a nullable read.

### Read a required value

Keep the original declarations, for example `val name by string(1u)` and
`val description by string(2u, required = false)`. Bind a required path once
when a consumer needs a non-null result.

```kotlin
val title = Product.required { name }
val descriptionPath = Product.path { description }
val request = Product.scan(
    select = Product.select { +title; +descriptionPath },
    where = title eq "Box",
    order = title.ascending()
)
val result = request.project(row)
val name: String = result[title]
val description: String? = result[descriptionPath]
```

`Product.required { name }` is short for `Product.path { name }.required()`.
Kotlin sees the same Boolean parameter type for both values of `required`.
Maryk therefore checks the schema when binding the path. A required leaf
under a chain of required embedded models works, as in
`Product.required { details.path { label } }`. An optional step, a specific
map key or a multi-type case makes the path conditional. Binding it as
required throws `IllegalArgumentException`. Use `path` for those reads.

Once bound, a `RequiredRef<Product, String>` returns `String`. For partial
rows use `result.read(title)` to check for `FieldValue.NotSelected` first.
If a selected required value is missing, the read throws
`IllegalStateException`. It never invents a default. Direct indexing of
raw values has no request graph and cannot tell why a field is missing.

### Construct a result from several fields

Import `maryk.core.query.dsl.*` and the `maryk.datastore.shared.get` and
`maryk.datastore.shared.scan` extensions. A projection combines the native
selection with a local constructor. No generated record is needed.

```kotlin
data class PriceTag(val name: String, val price: Double)

val title = Product.required { name }
val cost = Product.required { price }
val tags = project(title, cost, ::PriceTag)
val amount: Double = store.get(key, select = cost).values.single()
val page = store.scan(
    select = tags,
    where = (title startsWith "Tea") and (cost inRange 1.0..10.0),
    order = cost.ascending()
)
val first: PriceTag? = page.values.firstOrNull()
```

The example assumes the key exists and the index supports the scan.
The original response remains available as `page.response` with row keys,
versions and aggregations. Use `page.nextCursor` for the next page.
For explicit requests, use `val request = Product.scan(select = tags)`
and `request.project(store.execute(request), tags)`.

Combine one to four inputs per `project` call. Inputs can include earlier
plans or a map projection. The request selects their combined properties.
Constructors run on the caller. Use the original scalar paths in predicates
and orders. String paths support `startsWith` and `matches`, comparable fields
support `oneOf` and `inRange`, and geographic paths support `withinBox`,
`withinRadius` and `withinPolygon`.

Use `request.project(row).read(tags)` to check a partial selection. If any
input was omitted the result is `FieldValue.NotSelected` and the constructor
does not run. A selected optional field can still pass null to the constructor.
Pair each response with the request that fetched it.

### Read all map entries and check field presence

A scalar path can filter or order a request. A projection can also return
a collection. Use `all` for a typed result from every entry of an embedded
map or incrementing map. Each level keeps its original key type and keys.

```kotlin
val allLabels = Catalog.project {
    editions.all { translations.all { label } }
}
val allNotes = Catalog.project {
    editions.all { translations.all { note } }
}
val page = Catalog.scan(
    select = Catalog.select { +allLabels; +allNotes },
    where = dutch eq "Titel"
)
val row = store.execute(page).values.firstOrNull()?.values ?: return
val result = page.project(row)
val labelsByEdition: Map<UInt, Map<String, String?>> = result[allLabels]
val oneLabel: String? = result[dutch]
```

Use `Catalog.get(key, select = allLabels)` for just one projection. Within
a projection, use `editions[1u].project { translations.all { label } }`
to read all translations of one edition. The same form works for an embedded
model or a multi-type case. A missing keyed or optional parent yields null.
An `all` step maps a missing or empty collection to an empty map. A missing
leaf normally stays null under its key. To require a value for every
existing entry, check the leaf when building the projection.

```kotlin
val names = Catalog.project { editions.all { translations.all { label.required() } } }
val byEdition: Map<UInt, Map<String, String>> = result[names]
```

This selects the same fields as the nullable form. A lookup of one
specific key can still return null, even when every stored label is required.

Pair each returned row with the request that fetched it. The view uses that
request's graph to distinguish selection from value presence. It does not
fetch data. A bare row cannot establish which fields were requested.

```kotlin
when (val field = result.read(dutch)) {
    FieldValue.NotSelected -> println("Not requested")
    is FieldValue.Present -> println(field.value ?: "Requested but absent")
}
```

Indexing the view throws for an unselected field. A wildcard covers an
individual key for the same leaf, while a key never covers the entire map.
Selecting part of a map does not select the whole map. The strings `"*"`
and `""` are literal keys. The existing `each { +label }` syntax builds
a graph directly. Use `all { label }` to also keep a reusable typed reader.
Map wildcard graphs support finite get and scan requests only. Use a scalar
path for filters and orders. To test a scan before opening a store, import
`maryk.core.query.orders.checkOrder` and call `request.checkOrder()`. The check
uses the same key, index and direction rules as the store. For a composite
index on group and title, ordering by title can work when the filter fixes
the group. Test the actual request so the check can see that filter.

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
| Select the same fields under every map key | [`each`](field-selections.md#every-embedded-map-value) |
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
