# Synchronization and live views

Use a finite update request to catch up once. Use a live flow to keep following
a query. For a newest-first list of revisions, see [history paging](history.md#getscan-update-history).

A client needs two kinds of version information. Save the **query checkpoint**
to resume the view and keep each **record version** to guard edits to that record.
A newly visible record can be older than the checkpoint.

## Observe current rows

Use `observeOne` for a record editor or `observeRows` for a list. Collect
the flow while the screen is visible. The [editable list guide](https://maryk.io/guides/build-an-editable-list/)
shows how to keep incoming changes separate from a draft.

```kotlin
import maryk.core.query.requests.scan
import maryk.datastore.shared.observeOne
import maryk.datastore.shared.observeRows

val person = dataStore.observeOne(Person, personKey)
val people = dataStore.observeRows(Person.scan(limit = 25u, allowTableScan = true))
people.collect { rows -> println(rows.size) }
```

Each collector opens its own live query. `observeOne` emits `null` while
the key is missing or filtered out. `observeRows` emits the initial ordered
list, including an empty result, then applies each event and emits the
updated list. An edit outside the projection can advance a row's version
or move it. One write can produce several events, including removal and
refill of a bounded window.

Cancelling collection closes the subscription. The same restrictions as
`executeFlow` apply, including those on historical cutoffs and
`eachValueGraph`. Use `executeFlow` directly for individual events or to
avoid copying a large result on each update.

## Get/Scan Updates

Use [`getUpdates`](../../src/commonMain/kotlin/maryk/core/query/requests/GetUpdatesRequest.kt)
for known keys and [`scanUpdates`](../../src/commonMain/kotlin/maryk/core/query/requests/ScanUpdatesRequest.kt)
for a query window. Here, `Person` has two string fields and `added` is the
successful add result for a person you edited. Run this in the `use` block
of a store that retains versions. Put the imports at the top of the file.

```kotlin
import maryk.core.query.dsl.select
import maryk.core.query.dsl.unaryPlus
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.updates.processUpdateResponse

val names = Person.select { +firstName; +lastName }
val changes = execute(
    Person.getUpdates(
        added.key,
        select = names,
        fromVersion = added.version,
        maxVersions = 100u,
    )
)

val response = execute(
    Person.scanUpdates(
        select = names,
        limit = 50u,
        orderedKeys = emptyList(),
    )
)
val rows = processUpdateResponse(response, emptyList())
```

The first call asks for chronological updates starting at the creation version.
The second constructs a view from an empty cache. Pass the previous ordered keys
and matching cached rows when reconciling an existing view.

### How many revisions are included?

`maxVersions` (default `1u`) bounds the history read for each selected record. In
RocksDB and FoundationDB, it applies per stored property, so it is not a bound on
the total number of returned record revisions. The current Memory and IndexedDB
paths limit grouped non-creation revisions and handle creation separately.
Use update-history requests when you need a page bounded by historical entries.
Returning more than one version requires `keepAllVersions = true`.

When a batch changes the same record more than once at a shared revision,
history returns one event for that key and revision. Replaying that event
reproduces the record after all writes at that revision. An engine that
assigns separate revisions returns the corresponding events in version order.

### Opening a live view

A live `GetUpdates` request follows the same key membership as a finite
`GetUpdates` request. Repeated keys keep their requested result positions.
Finite responses carry each key's chronological revisions once.
At every `fromVersion`, a point subscription opens with its ordered keys and
checkpoint, followed by any retained hard-delete notices, an empty
`InitialValuesUpdate` that clears the cache, and one projected snapshot per
visible key in the requested order. Apply these events in order. The snapshots
share the checkpoint and carry each record's actual revision separately when
it differs. The rebuild works with a partial cache even if history omitted
an earlier field edit. Use finite `GetUpdates` for chronological revisions or the paged history APIs
for newest-first results.

For live `GetUpdates` and `ScanUpdates`, `fromVersion` bounds the opening
history. After opening, the stream follows changes to the view from its storage
snapshot, including a live write whose record revision is below `fromVersion`.
When a live edit changes only unselected fields and leaves the row in the
same position, apply the empty `ChangeUpdate` to advance its cached revision.

With retained history and no field projection, the default current reader can
return an empty `ChangeUpdate` when an accepted replication revision is still
the record head. Catch-up clients can replay that revision to keep older
updates stale.

### Rebuild the ordered result

A finite [`UpdatesResponse`](../../src/commonMain/kotlin/maryk/core/query/responses/UpdatesResponse.kt)
starts with an `OrderedKeysUpdate` that identifies the members of the result
and their final order. The following [events](../../src/commonMain/kotlin/maryk/core/query/responses/updates/IsUpdateResponse.kt)
can include additions, changes and removals. Pass the complete response to
`processUpdateResponse`, as in the example above.

Finite `GetUpdates` and `ScanUpdates` with explicit `orderedKeys` include an
`orderedView` with projected rows from the same storage snapshot as the
chronological response. It carries the response's query checkpoint.
`GetUpdates` uses the order of the distinct requested keys. The helper uses that
snapshot, so a state restore that reuses earlier revision numbers can still
replace stale cached values. The chronological events remain available in
`updates`. Responses from older servers can omit `orderedView`.

Even on the first read, events arrive in version order. The first addition can
belong at the end of the finished list. When the snapshot field is absent,
the helper applies events by key and uses the response's ordered keys to
assemble the list. Use an empty list when fetching the complete initial state.
An earlier patch can be skipped if its row is absent from the cache and a
later complete addition supplies the row. Every key in the final order
still needs a cached row or a complete addition.
For an incremental read, supply the complete projected rows held at the
previous checkpoint. Legacy replay skips changes already included in a
supplied row of the same lifetime and keeps it over an older image of that
lifetime. All changes at a newer shared revision still apply in event order.
Use the response checkpoint to
resume the query and the replayed row's `lastVersion` for a guarded edit.
For an incremental request, the checkpoint stays at or above
`fromVersion - 1` even when the result shrinks or becomes empty. An explicit
`toVersion` caps the checkpoint.
For `GetUpdates`, the observed revisions come from matching rows at the
requested snapshot and any reported hard deletions.
For bounded `ScanUpdates`, the observed revisions come from rows at the
requested snapshot and reported deletions. When the response includes an
`orderedView`, all of its row revisions count toward the checkpoint.
When an older row enters the result, its addition carries an optional
`recordVersion`. Older messages omit this field and replay uses the event
version in that case. A newer client needs an updated server to obtain the
original row revision for these catch-up additions.

### Hard deletes and reused keys

With a ready update-history index and a positive `fromVersion`, an
unfiltered primary-key `ScanUpdates` includes retained hard deletes at
their recorded revisions. Each deleted key can occupy a slot in the
finite update window. Its key remains available on the returned removal event.
An explicit ordered cache rebuild uses the primary rows to fill its limit
regardless of these deletion slots. For finite responses, those rows are in
`orderedView` and the chronological events keep their own window in
`updates`. Ordered subscriptions fill their opening view from primary rows
and report actual deletions of cached keys separately.
Unfiltered `GetUpdates` with a positive `fromVersion` also includes
retained hard deletes after tombstone compaction or key reuse. The
update-history index can retain these events even when old record values
are unavailable. Versioned RocksDB and FoundationDB stores opened without
that index read deletion records retained for a future index build and
deletion records in any previously populated index.
Use `filterSoftDeleted = false` to receive changes for
soft-deleted records, including the soft-delete transition.
When updates share a revision, deletions and changes to existing records are
emitted before additions. A replacement can then claim a unique value released
by a deletion or change at that revision.

When Memory returns archived and current lifetimes of the same key, it includes
the retained deletion revision between their creation events.
When a cached key has been reused, replay ignores additions from an earlier
creation and record changes or deletions older than the cached row's creation.
View-only removals apply to the query membership and carry its checkpoint.
When the query includes soft-deleted rows, a soft-deleted row that leaves
because of the query boundary receives a `NotInRange` removal. Its
soft-delete transition is still available as a change when selected by
the query.

### Reconcile a live query window

For a newest-first `scanUpdates` subscription that uses the update-history
index, pass `orderedKeys = emptyList()` to receive the initial rows, or pass
the keys already cached to reconcile that view. Ordered scan subscriptions
with an explicit cache list remove the cached rows, then send a complete
projected snapshot in query order. Rows are refreshed even when their
revisions precede the checkpoint, since a state restore can reuse those
revisions for a different lifetime. Omitting `orderedKeys` keeps
the existing subscription behavior: the opening message announces the keys,
and creation events from the initial scan are suppressed. Subsequent writes
produce live updates.

A live view may fetch a complete current row when a record enters its filter or
refills its window. If that read includes newer queued commits, the addition uses
the row's actual last version and already-included deltas are suppressed. This
keeps list operations and other non-idempotent changes from being applied twice.

### Filters that follow references

When a live value filter follows a record reference, a write to the referenced
model can change membership without editing the requested record. The
subscription refreshes the same query after writes to its owner or referenced
models, including an intermediate reference. It can coalesce commits into one
consistent view and skips identical results. The view checkpoint covers the
revisions included in that refresh. A confirmed owner deletion keeps its own
source revision. If the store cannot establish the departing owner's lifetime
or deletion reason, the subscription reports a gap and must be reopened.
A window opened newest-first keeps its descending revision and key order.
Apply a later `InitialValuesUpdate` as a complete replacement when the refresh
changes existing rows or their order.
Changes-only subscriptions continue to describe revisions of the requested
records.

For a live `ScanUpdates` refill, a retained tombstone does not occupy a slot
in the primary result window.
If the removed key already matches again at a newer revision when the refill
reads it, the listener emits a removal followed by that complete addition,
preserving intervening edits. A refill at the change's exact revision retains
the usual delta response.
If a filter or index read sees a newer lifetime while processing an older
edit, the listener waits for the original deletion notice when the store
guarantees ordered delivery for that key. The removal carries the deletion's
revision. This also applies when an edit and a soft delete share a revision.
If the listener cannot establish how the cached lifetime ended, it reports a
gap so the caller can reopen. A full ordered window can refill with another
matching key.
Ordering is derived from the same fetched values. Use finite history queries when
every retained revision is needed instead of a current live view.

### Newest-first subscription ordering

The newest-first shortcut requires a current `scanUpdates` request with
`fromVersion = 0`, no upper version, no start key or explicit order,
`includeStart = true`, and `maxVersions = 1`. A version-bounded scan uses
the query's normal scan order before applying its limit. Reusing a key in
Memory preserves newest-first ordering for eligible current queries.

When `FetchByUpdateHistoryIndex` supplies newest-first ordering, the initial
`OrderedKeysUpdate.sortingKeys` contains each corresponding key's complete source
version as eight unsigned big-endian bytes. These versions remain available when
`select` omits the latest changed property. Live history windows compare source
versions when adding or moving records, so an older queued event cannot displace
a newer row already fetched by a listener. This uses the existing optional
sorting field and does not change stored records.

Live scans retain their original cursor boundary for additions and refills,
including when deletion leaves the visible window empty. The public projection
also remains unchanged while internal reads obtain values needed for ordering.

When `ScanUpdates` uses the update-history index, rows are ordered by descending
revision, then descending record key for tied revisions, including live updates.
An accepted replicated revision advances that order even if the field values
stay the same. RocksDB and FoundationDB check the primary creation and latest
revision before a damaged marker can affect a live record's position.
If an inspected older index row exposes a missing latest revision, the scan
reports a storage error before returning the window. All three persistent
stores check for surviving primary rows before reporting a hard delete for a
key with missing creation metadata during window reconciliation.
The separate finite `ScanUpdateHistory` cursor API retains its existing ascending
key order within a tied revision.

### Continuing a history scan

On RocksDB, FoundationDB and IndexedDB, ordinary finite `ScanUpdateHistory`
and `GetUpdateHistory` requests walk the index until they have a page and one
matching lookahead entry. A selective filter may need more index rows. These
requests validate the evidence they encounter, but do not independently check
for every missing index event. An ordinary cursor requires a restart after a hard
delete or index repair for its model. Reference filters also require a restart
after the datastore revision changes. Unreferenced history scans are unaffected
by writes to other models.

Replaying history or repairing an index entry for the queried model requires a
fresh scan in either mode. These operations can restore an event in a page
already returned, including when key reuse or tombstone compaction repairs a
deletion entry.

### Verified history reads

Use `store.readVerifiedUpdateHistory(request)` on a local store with index maintenance when
missing events must be detected.
The opening page audits the requested revision and key range against independently
retained primary evidence, even for a small page limit. Verified continuations
reuse that audit and check the index ranges needed for the page. Use
[update-history index verification and repair](../../../store/shared/docs/migrations.md#update-history-index-verification-and-repair)
to check an entire model on demand and recover affected rows from retained data.

Finite history queries check surviving primary data before reporting a hard
delete, including when the requested window begins after the record was created.
IndexedDB reports conflicting index and change-log payloads for a retained
revision. When only one copy of a change survives, it checks that replaying the
change reproduces the retained snapshot. Historical change and update reads
also check snapshot keys within the history window they need to detect missing
intermediate changes. IndexedDB reads recent change-log candidates newest first
until it can satisfy `maxVersions` and its lookahead. A projection can require
more candidates, and the creation event can be read separately. Use the
full maintenance audit to check older index entries and replay matching
IndexedDB index and change-log payloads against retained snapshots.

Verified ranges are held in a bounded cache on the store instance. Resume
a verified cursor on the same instance. If its verification has been evicted, or the
store has reopened, restart at the first page. Newer writes beyond the cursor's
upper version remain outside the paged result, including ordinary edits and
soft deletes.

After a hard delete, verified continuations check the unread matching revisions in
the required ranges against the verified history. Erasing a record excluded
by the query or a revision already returned allows paging to continue if the
unread revisions are intact. Erasing an unread revision requires a restart,
even if the record is recreated with the same key and revision numbers.
Each new lifetime of a record with retained history gets a marker when the
record is created. A hard delete removes that marker with the record. The
store uses these markers to verify unread revisions regardless of how many
unrelated hard deletes occurred. Existing records can be read without
backfilling markers.

When a filter follows a record reference, verified continuations recheck historical
matches in the unread portion of the required ranges after a datastore write.
If a previously excluded revision starts matching, or an unread match
disappears, the continuation raises a storage error before returning a page.

Pass a verified cursor back to `readVerifiedUpdateHistory`. Opening a
verified read with an older or ordinary cursor performs the initial audit. On FoundationDB, a concurrent mutation during the initial audit can
require restarting the scan.

### Reconciling cached keys

Pass `orderedKeys` to reconcile a previously returned key list with the selected
window. A newly visible key gets one addition containing its selected snapshot.
When FoundationDB runs without retained values, finite incremental
`getUpdates` requests and `scanUpdates` requests with `orderedKeys` also use
snapshot additions for changed cached rows. During scan subscription reconnect,
a `NotInRange` removal precedes the replacement snapshot for each refreshed key.
In Memory, IndexedDB, RocksDB, and FoundationDB, scan subscriptions with an
explicit `orderedKeys` list send the opening removals before inserting snapshots
in final result order. This applies at every `fromVersion`, including zero and
newest-first openings. The snapshots share the query checkpoint and carry each
row's actual revision separately when it differs.
Changed cached rows are refreshed from the opening snapshot. If cached survivors
are out of order, reconnect refreshes those rows too.
Applying both events through `processUpdateResponse` drops fields or collection
members removed since the checkpoint and preserves ordinary live insertions
at repeated point-query positions.
Use the opening `OrderedKeysUpdate` as the authority for the order of the
initial result when reconciling several rows.
An absent key gets a `HardDelete` or `SoftDelete` removal only when the store
can identify its deletion revision within the requested window. Otherwise it
gets a `NotInRange` removal at the final query checkpoint. An ordered
subscription opening sends that membership removal for every cached key,
including when it reports a deletion. This lets a restored store clear a cached
lifetime created after the reported deletion. `getUpdates`
and ordered reconciliation can read a retained replication tombstone by key
even when the update-history index is disabled. `getUpdates` reads each requested
key once, in the order of its first occurrence.

## Applying replicated changes

Replication's `InitialChangesUpdate` carries each record's complete revisions in
strictly increasing version order, with each version present once even when the
record appears in multiple groups. Every revision must be at or below the update
envelope's version. Stores reject violations of these version constraints before
applying any prefix or advancing their clock. Independently delivered stale
updates retain their existing no-op behavior.
