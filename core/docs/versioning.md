# Versioning in Maryk

When Jane Doe becomes Jane Lee, the record keeps its key and gets a new
version. Keep the version returned by the write if you need to read that
revision later or guard a subsequent edit.

To read earlier values, open the store with `keepAllVersions = true` before
writing them. For newest-first history pages, also enable
`keepUpdateHistoryIndex = true` where supported. Turning on retention later
cannot recover discarded values.

## Versions vs model versions

| Value | Meaning | Example |
| --- | --- | --- |
| Record version | The revision of one record. Several records can change at the same version. | Guard a [change](query/reads-writes.md#change) with the version you read. |
| Query checkpoint | The boundary through which you have applied updates for a particular view. | [Resume a subscription](query/updates.md) after a disconnect. |
| Model version | The revision of a schema. | Check compatibility when opening a store with a changed model. |

A record that enters a result can be older than the query checkpoint. Keep the
two values separately. When replaying revisions from another store, the
original data versions can be preserved.

## Published API compatibility

Library releases have their own version numbers. The [JVM compatibility
policy](../../store/shared/README.md#published-api-compatibility) compares public
binary signatures against the latest release. When changing a stored model,
check [schema compatibility](https://maryk.io/guides/change-models-safely/) separately.

## Reading a previous state

Most read requests can include `toVersion`.

```kotlin
val historic = store.execute(
    Person.get(
        key,
        toVersion = previousVersion
    )
)
```

If the store was opened without historic retention, only current values are available.

## Changes: history grouped per object

Use `GetChanges` when you know the keys. Use `ScanChanges` when you want changes for a range or query.

```kotlin
val changes = store.execute(
    Person.getChanges(
        key,
        fromVersion = lastSeenVersion,
        maxVersions = 100u
    )
)
```

`GetChanges` and `ScanChanges` return changes grouped by object and version. They are useful for audit views, object history screens and targeted sync.

See [changes grouped by record](query/history.md#getscan-changes).

For newest-first pages bounded by distinct record-version entries, use
`getUpdateHistory(key, limit = 25u)` or `scanUpdateHistory(limit = 25u)`. Both use
`UpdatesResponse.nextCursor` for continuation and require a ready update-history
index as well as retained values. Their page limit is independent of the
property-history `maxVersions` behavior in RocksDB and FoundationDB.
See [update-history paging](query/history.md#getscan-update-history).

## Updates: chronological stream

Use `GetUpdates` or `ScanUpdates` for chronological additions, changes and
removals. A removal can also mean a record left the query. To catch up on
retained hard deletes across a model, use a positive `fromVersion`, an
unfiltered primary-key scan and a ready update-history index. See
[hard deletes and reused keys](query/updates.md#hard-deletes-and-reused-keys)
for the requirements by request and engine.

```kotlin
val updates = store.execute(
    Person.scanUpdates(
        fromVersion = lastSyncedVersion,
        filterSoftDeleted = false,
        maxVersions = 100u
    )
)
```

The example above is a catch-up query. Its version bound and `maxVersions`
mean it follows the normal scan order when selecting records, even with no
explicit `order`. The [default current window](query/updates.md#newest-first-subscription-ordering)
can use the update-history index to select recently changed records first.
The events for synchronization still run in chronological order.

See [`GetUpdates`/`ScanUpdates`](query/updates.md#getscan-updates).

## Live update flows

For live views, use `executeFlow` with a supported `Get`, `Scan`, `GetUpdates`
or `ScanUpdates` request. Collection starts the initial read and subscription.
Each collector owns a separate subscription. Cancelling collection releases
its listener or Remote stream. A historical `toVersion` is invalid on a live request.

`Get` and `Scan` emit an initial values snapshot followed by additions, changes
and removals. Update requests emit their requested initial updates before live
changes; that initial response is not necessarily a complete values snapshot.

```kotlin
val livePeople = store.executeFlow(Person.scan(limit = 50u, allowTableScan = true))

livePeople.collect { update ->
    // apply update to UI, cache or another store
}
```

This live view tracks up to 50 records. The small tutorial model uses a UUID key
and has no name index, so the example explicitly permits a table scan. For a
larger collection, choose a [key range or an index](query/reads-writes.md#scan).

## Sync pattern

A UI or cache sync client needs a complete initial snapshot and a checkpoint that belongs to
that snapshot. The highest version on an arbitrary scan page is not a safe
checkpoint: other pages can contain older records or concurrent writes.

1. With retained history and snapshot support, call `captureSnapshotVersion()`
   from `maryk.datastore.shared` once. The result is an exclusive boundary.
   For a positive boundary, use `boundary - 1uL` as the inclusive `toVersion`
   on every initial scan page. Follow `nextCursor` until it is absent. A zero
   boundary has no earlier version to scan.
2. Apply every page before persisting the exclusive boundary as the initial
   checkpoint. For example, a boundary of 101 includes versions through 100
   in the initial scan and starts catch-up at 101. If you already have the
   inclusive `version` from [readAtSnapshot](query/reads-writes.md#read-several-results-at-one-version),
   use it directly for the scan. A FoundationDB native read version cannot
   serve as a Maryk sync checkpoint.
3. Fetch subsequent chronological updates with
   `ScanUpdates(fromVersion = checkpoint, filterSoftDeleted = false)`.
   Enable the update-history index on a persistent source to include retained
   hard-delete events in an unfiltered primary-key catch-up scan.
4. Apply complete returned revisions in source-version order. When replaying into
   a Maryk store, await each target `processUpdate` call before sending the next.
   Do not treat a record/page limit or
   a property-history `maxVersions` cap as proof that synchronization is complete.
5. Persist the checkpoint only after all updates through it have been applied.
   `fromVersion` is inclusive, so handle the repeated boundary revision on resume.
6. Use `executeFlow` for ongoing updates and resume from the persisted checkpoint
   after interruption. Newest-first update-history pages are for browsing history;
   they are not a chronological replication feed.

For an initial copy into another Maryk store with source versions and complete
retained history, use the shared
[backup and restore helpers](../../store/shared/docs/backup-restore.md).

If the client can miss long periods, keep enough history on the server to cover the expected offline window. If history was compacted or disabled, fall back to a fresh full scan.

## Concurrency checks

Change operations can include checks. Use them to guard against stale writes:

```kotlin
Person.change(
    key.change(
        Check(Person.ref { lastName } with "Doe"),
        Change(Person.ref { lastName } with "Roe")
    )
)
```

This is useful when a UI edits a value that may have changed since it was loaded.

## Version representation

A version is an unsigned 64-bit integer containing a Hybrid Logical Clock:

| Version bits | Contents |
| --- | --- |
| Upper 44 bits | Physical time in milliseconds since the Unix epoch |
| Lower 20 bits | Logical counter for events in the same millisecond |

The logical part supports high write density within a single millisecond while preserving total ordering for generated store versions.

For background, see the [Hybrid Logical Clocks paper](https://cse.buffalo.edu/tech-reports/2014-04.pdf).

## Operational notes

- Enable `keepAllVersions` before you need history. It cannot reconstruct changes that were never retained.
- Point-in-time export and portable logical backup use one captured version for
  every scan page only when the store provides an authoritative snapshot boundary.
  Stores without that capability reject the operation rather than exporting mixed
  pages. Without historic retention, a current-state export can include concurrent
  writes across pages instead.
- Keep model IDs stable in `dataModelsById`; IDs are part of store identity.
- Prefer `GetChanges` for one-object history and `ScanUpdates` for synchronization.
- Use reference graphs with history requests to limit returned fields.
- Test migration plans with representative stored data before changing keys, indexes or property definitions.

## Backup versions and retention

Choose a [portable backup](../../store/shared/docs/backup-restore.md) according
to what you must be able to read after restore. State records, binary state
archives and history backups each have their own version number.

| What must survive? | API and format in this source tree | Target store |
| --- | --- | --- |
| Current values, soft-delete state and creation/update versions | [State](../../store/shared/docs/state-backups.md) · `backupState` / `restoreState` · record format 2 | Disable `keepAllVersions`. Earlier field values are unavailable. |
| Retained record revisions, including soft-delete transitions | [History](../../store/shared/docs/history-backups.md) · `backup` / `restore` · format 4 | Enable `keepAllVersions` on both stores. Coordinate hard deletes and replay of older revisions throughout capture. |

The default binary state archive (version 3) includes the source model
definitions alongside the version 2 records. To read a version 2 state
archive, supply the original source definitions separately.

History restore also accepts history format 3 for models without incrementing maps.
See the [format and schema rules](../../store/shared/docs/backup-reference.md#formats-and-schema-compatibility)
before restoring an older archive. Model names and major versions must match.
Review minor and patch changes for schema compatibility as well.

Start with an isolated, empty target. Restore commits in batches, so an error
can leave earlier batches in place. Validate the result before switching over.
Protect the destination, check integrity and publish an archive only after
the writer completes.
