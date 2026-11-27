# Versioning in Maryk

Maryk assigns every stored value change a monotonically ordered version. Versions make four workflows possible:

- read a record as it looked at an earlier version,
- fetch the changes for one record or a scan range,
- stream live additions, changes and removals,
- synchronize another store or client by replaying update responses.

Versioning is store-backed behavior. To retain historic values, open the store with `keepAllVersions = true`. For newest-first historical pages, also enable `keepUpdateHistoryIndex = true` where supported.

## Versions vs model versions

Maryk uses two different ideas that are easy to confuse:

| Version kind | Purpose |
| --- | --- |
| Data versions | generated per write by the store. Used by `toVersion`, changes, updates and history. |
| Model versions | schema definition changes. Used by store migration logic and compatibility checks. |

This page is about data versions.

## Published API compatibility

For a published JVM module, the compatibility baseline is the latest released
public API. Minor and patch releases keep public binary signatures compatible.
An intentional removal or signature change needs a major release and migration
notes. Check the released baseline before changing a public type, constructor,
method, property, or serialized default; an unreleased branch is not itself a
compatibility promise.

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

See [`GetChanges`/`ScanChanges`](query.md#getscan-changes).

For newest-first pages bounded by distinct record-version entries, use
`getUpdateHistory(key, limit = 25u)` or `scanUpdateHistory(limit = 25u)`. Both use
`UpdatesResponse.nextCursor` for continuation and require a ready update-history
index as well as retained values. Their page limit is independent of the
property-history `maxVersions` behavior in RocksDB and FoundationDB.
See [update-history paging](query.md#getscan-update-history).

## Updates: chronological stream

Use `GetUpdates` or `ScanUpdates` when chronological order matters. Updates include additions, changes and removals, including hard deletes.

```kotlin
val updates = store.execute(
    Person.scanUpdates(
        fromVersion = lastSyncedVersion,
        maxVersions = 100u
    )
)
```

`ScanUpdates(order = null)` can use the update-history index when the engine was opened with `keepUpdateHistoryIndex = true`.

See [`GetUpdates`/`ScanUpdates`](query.md#getscan-updates).

## Live update flows

For live views, use `executeFlow` with a `Get`, `Scan`, `GetUpdates` or `ScanUpdates` style request supported by the store. Collection starts the initial read and subscription; merely obtaining the flow does not start either. Each collector owns a separate subscription. Cancelling collection releases its listener (or Remote stream). A historical `toVersion` is not allowed on a live request.

`Get` and `Scan` emit an initial values snapshot followed by additions, changes
and removals. Update requests emit their requested initial updates before live
changes; that initial response is not necessarily a complete values snapshot.

```kotlin
val updates = store.executeFlow(Person.scan())

updates.collect { update ->
    // apply update to UI, cache or another store
}
```

Use this for desktop screens, local caches, and sync loops that should keep running after the first fetch.

## Sync pattern

A UI or cache sync client needs a complete initial snapshot and a checkpoint that belongs to
that snapshot. The highest version on an arbitrary scan page is not a safe
checkpoint: other pages can contain older records or concurrent writes.

1. With retained history and snapshot support, call `captureSnapshotVersion()`
   (from `maryk.datastore.shared`) and use that boundary as
   `toVersion` for every initial scan page. Follow `nextCursor` until it is absent.
2. Apply every page before persisting the captured snapshot boundary.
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
| upper 44 bits | physical UNIX millisecond timestamp, |
| lower 20 bits | logical counter for multiple events in the same millisecond. |

The logical part supports high write density within a single millisecond while preserving total ordering for generated store versions.

For background, see the [Hybrid Logical Clocks paper](https://cse.buffalo.edu/tech-reports/2014-04.pdf).

## Operational notes

- Enable `keepAllVersions` before you need history. It cannot reconstruct changes that were never retained.
- Point-in-time export and portable logical backup use one captured version for
  every scan page only when the store provides an authoritative snapshot boundary.
  Stores without that capability reject the operation rather than exporting mixed
  pages. Without historic retention, a current-state export can include concurrent
  writes across pages instead.
- A portable backup uses format version `2`. Restore accepts only the exact
  manifest version, so a format change must increment the version and document
  any compatibility reader; it must not silently reinterpret old data.
- A portable backup contains complete versioned changes, including the
  soft-delete transition/state at its snapshot. Hard deletion can erase earlier
  history in persistent engines; capturing a version does not preserve erased
  rows. Coordinate hard deletion with backup creation, or use soft deletion until
  the backup completes. Keep its
  destination encrypted and access-controlled; writer implementations should
  add integrity checks and publish only after completion.
- Restore portable backups into an empty disposable store. Restore is streaming,
  not globally transactional, so validate and switch to the restored store only
  after it succeeds. Restore rejects a mismatched major model version; review
  minor/patch schema compatibility before restoring. The target must also keep
  all versions so restore preserves the backup's history.
- Keep model IDs stable in `dataModelsById`; IDs are part of store identity.
- Prefer `GetChanges` for one-object history and `ScanUpdates` for synchronization.
- Use reference graphs with history requests to limit returned fields.
- Test migration plans with representative stored data before changing keys, indexes or property definitions.
