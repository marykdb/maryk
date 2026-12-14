# Model migration contract

Model migrations change an application's schema. They are separate from the
[storage format upgrade](storage-format-upgrades.md) performed when opening
a supported older persistent layout. Read the engine guide for its ownership and startup rules.

## Schema compatibility

Stores compare persisted model definitions with configured models at opening.
New models, compatible property/index additions and relaxed validation can be
handled automatically. Removing a property is compatible when the target
reserves its index, name and all its aliases. Carry those reservations forward
in subsequent schemas. Dropping a reservation requires an explicit migration
because retained rows and history can still contain the old field. Incompatible
types and stricter constraints also need a migration. Keep reference key widths
and dependent definitions compatible.

A compatible change to an embedded model can require publication of the
root's stored schema bundle even when none of the root's own fields changed.
The published bundle carries the embedded model's reservations forward.

When a new secondary index can produce entries for existing records, opening
builds those entries from primary records and retained revisions. An alternative
index (`AnyOf`) can produce entries from any of its available branches. An index
using `ReferenceToMax` can produce entries for records with the referenced
field absent. Changing that fallback's encoded maximum also rebuilds the
existing index and replaces the old entries before publishing the new schema.

Adding an optional field with a default does not backfill existing records.
The typed values accessor can return the default for an absent field while
the raw value remains absent. A new record created with defaults enabled stores
that value on insertion.

IndexedDB reads retained change logs against the active schema. It omits
operations on explicitly retired fields and preserves the revision and
the order of the remaining operations.

## Phases and outcomes

Configure hooks in `MigrationConfiguration`. Each receives a `MigrationContext`
for the concrete store, including stored/target models, attempt and previous state.

| Phase | Hook |
| --- | --- |
| Expand | `migrationExpandHandler` |
| Backfill | `migrationHandler` |
| Verify | `migrationVerifyHandler` |
| Contract | `migrationContractHandler` |

Hooks return `MigrationOutcome.Success`, `Partial`, `Retry` or `Fatal`.
Persisted progress includes phase, status, attempt, cursor, message and version
range. `MigrationContext.previousState` supplies resumable progress. IndexedDB
pauses opening on `Partial`; RocksDB and FoundationDB also expose startup/background
controls described in their engine guides. Make callback side effects safe to retry.

## Target identity and recovery

Pending application migrations are bound to the complete target schema, including
dependent definitions and reference widths. The checkpoint and its target digest
are persisted together. Reopening with the source schema or a different target,
even one using the same version number, fails before opening callbacks run. Resume
with the original target. Changing a version string cannot authorize skipping
completed phases.

Before upgrading a store with a pending migration, check whether its target
uses two differently named enums with equal cases. Older builds could omit
one of those definitions from the digest, especially for dynamically loaded
models. Finish that migration with the build and target that started it, then
upgrade. Record imports can recognize the older digest. A pending migration
still requires an exact match, so never replace its digest to force a resume.

Older unfinished checkpoints without a target digest cannot establish which schema
already rewrote their rows. They require authoritative recovery of the intended
target and progress; do not delete the checkpoint to bypass the guard. A final
marker can be cleaned automatically only when the independently published schema
proves that its target was completed. Normal state serialization and storage-format
versions are unchanged.

When a model appears new, startup checks for retained primary data and
replication tombstones before publishing a schema. If the record directory is
missing but those rows survive, recover the schema that wrote them before
reopening the store.

## Operator controls

RocksDB and FoundationDB expose `pendingMigrations`, `migrationStatus`,
`migrationStatuses`, `awaitMigration`, `pauseMigration`, `resumeMigration` and
`cancelMigration`. These controls apply to model migrations; they are not a way
to bypass an unfinished opening storage-format conversion.

Operator semantics:
- `awaitMigration(modelId)` returns normally when migration completes successfully.
- `awaitMigration(modelId)` completes exceptionally with `MigrationException` if migration fails or is canceled.
- `pauseMigration(modelId)` only affects pending/background progress. It does not interrupt a currently running phase step.
- While paused, the model remains request-blocked.
- `resumeMigration(modelId)` allows the next background loop iteration to continue from the persisted `MigrationState`.
- After `cancelMigration`, the current store instance keeps the model blocked. Reopening the store resumes from the persisted phase/cursor.

## Secondary index verification and repair

IndexedDB, RocksDB and FoundationDB implement `SecondaryIndexMaintenance`.
Run the check on an open store with the model's registered numeric ID. The
check derives expected current entries and historical membership transitions
from primary records and retained history, even when index coverage metadata
is valid. It also checks for unexpected current and historical entries. A
missing entry and an unexpected entry can leave the total row count unchanged.

```kotlin
val before = store.verifySecondaryIndexes(1u)
if (!before.isComplete) {
    store.repairSecondaryIndexes(1u)
    check(store.verifySecondaryIndexes(1u).isComplete)
}
```

Repair checks again under the store's maintenance safeguards and returns the
counts it found before rebuilding. A repair with no findings leaves the indexes
as they were. Counts distinguish missing entries and unexpected entries in
each index. One record can contribute several entries. The check compares
stored historical markers with the record at the marker's revision. A
soft-deleted record can retain an activation for its stored value. A removal
marker can also rely on the deletion to establish invisibility. IndexedDB
also counts missing cleanup rows used by hard delete. Verification leaves
primary records and live index rows untouched. FoundationDB uses temporary
scratch rows to replay retained history and pages historical reads in bounded
transactions.

RocksDB and FoundationDB check creation metadata against the primary table in
current-only stores and against retained creation records when history is enabled.
They stop secondary index maintenance when this metadata is missing
or inconsistent, even when the only evidence left is a primary property row.
Automatic rebuilds on open also check this metadata before clearing existing
indexes. Recover the primary metadata before rebuilding the index.

Repair rebuilds the model's secondary indexes, including the removal transitions
needed for historical scans. RocksDB replaces them in one transaction. IndexedDB
serializes writers and fences reads during the rebuild. FoundationDB stops the
check if a concurrent commit changes the datastore revision and uses its schema
fence to publish the rebuild. If a fenced rebuild is interrupted, reopen with
the same model definitions and retention settings to resume it. After FoundationDB
publishes a new fence epoch, reopen other connections that still use the old
epoch. Run fresh scans or recreate subscriptions to get the repaired result set.

These maintenance calls can delay requests queued on the same store handle.
Schedule full checks and repairs outside latency-sensitive traffic. With
FoundationDB, a separate open handle can run the check while other handles
serve reads. A concurrent write can invalidate the check, which must then
be retried.

The check covers membership derived from readable data. Unique indexes and
update-history indexes use separate coverage. Repair can restore membership
only for primary data and history the store still retains.

Adds, changes, and deletes check for primary rows when the current directory
entry is missing. They report a storage error if those rows survive, including
when a replication tombstone would otherwise acknowledge a stale update.
The same rule applies when rebuilding legacy replication tombstones at startup.
If a candidate key still has primary data, startup stops before writing a
deletion marker for it. Recover its directory metadata and retry the open.
Versioned mutations reject a latest version that is missing or precedes
creation. Replay rejects malformed replication tombstones. Recover the record
metadata before retrying the write.

## Update-history index verification and repair

RocksDB, FoundationDB and IndexedDB implement `UpdateHistoryIndexMaintenance`
when opened with `keepUpdateHistoryIndex` enabled. The check reads independent
primary data for a registered model and looks for missing event rows, invalid
markers, or conflicting IndexedDB payloads, even when index coverage metadata
reports a completed build. With `keepAllVersions` it checks retained revisions
in both directions. A live index event with no corresponding primary revision
is evidence of missing history, and repair preserves that evidence for recovery.
In current-only mode RocksDB and FoundationDB check
the latest revision of each live record. IndexedDB orders live records from
primary data and checks its hard-delete indexes in current-only mode.

```kotlin
if (!store.verifyUpdateHistoryIndex(1u)) {
    store.repairUpdateHistoryIndex(1u)
    check(store.verifyUpdateHistoryIndex(1u))
}
```

Repair restores missing rows and replaces invalid markers in place
using retained revisions and independent hard-delete evidence. RocksDB and
FoundationDB can recover a hard-delete marker from a retained replication
tombstone. IndexedDB can also recover either deletion index from the other
after the tombstone has been compacted. Compaction and record-key reuse
preserve recoverable hard-delete history in the same transaction that clears
the tombstone. Compaction reports a storage error when it finds a malformed
tombstone version or a tombstone beside primary rows whose creation metadata
is missing. This check also runs when history and its index are disabled.
Compaction preserves the conflicting marker for diagnosis and must run
outside application transactions. A malformed replication tombstone version
also makes full history-index verification fail. Index repair reports a
storage error and leaves the tombstone in place. IndexedDB replays
changes against retained snapshots during verification, including when the
stored change log and index agree.
Repair uses the same check before copying a payload into the index. When a
change cannot reproduce its snapshot, repair preserves the surviving evidence
and reports the conflict. IndexedDB change and catch-up reads also compare
the copies available in the requested version range.

Verification and repair run on demand. They traverse the applicable primary
data and can be expensive for large models. Repair writes only entries that
need recovery and can be retried if interrupted. FoundationDB aborts the operation
if it detects a concurrent datastore mutation. Start a fresh history scan from
the first page after repair to include recovered events.

## Observability

Use `migrationMetrics`, status payloads and the configured audit reporter to
monitor progress and retries. Durable audit history is opt-in through
`persistMigrationAuditEvents`; inspect it with `migrationAuditEvents`.
Engine-specific guides describe lease ownership, transaction fences, dependency
publication and background continuation.

RocksDB and FoundationDB report a storage error if a persisted audit entry
is malformed or belongs to a different model. A failed read does not mean
the migration had no events. Both stores validate the entire log before
appending, including entries about to expire under the retention limit.
Preserve the original log for recovery before retrying.

Migration IDs and version strings occupy one line each in a checkpoint.
They cannot contain carriage returns or line feeds. Messages can span lines.
The nullable legacy state reader accepts omitted optional fields but rejects
duplicate fields and malformed text. Store startup uses the stricter reader
that also requires a complete checkpoint.

## Engine guides

- [RocksDB](../../rocksdb/documentation/migrations.md)
- [FoundationDB](../../foundationdb/docs/migrations.md)
- [IndexedDB](../../indexeddb/docs/migrations.md)
