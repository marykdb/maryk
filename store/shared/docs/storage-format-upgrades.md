# Storage format upgrades

Maryk **0.15.0** opens **storage format 2** directly. RocksDB and IndexedDB
can upgrade the released unversioned layout from **Maryk 0.13.0** during
startup. FoundationDB opens format 2 stores from **Maryk 0.14.0** after migrating
their [clock layout](../../foundationdb/docs/storage.md#opening-storage-format-2).
Memory has no persisted layout, and Remote inherits its backend's behavior.

For RocksDB and IndexedDB, Maryk **0.14.0** can be used as an intermediate
release when needed. For earlier releases, consult their supported upgrade paths.
Storage format, application model versions, replication cursors and portable
backup formats have separate compatibility requirements.

## FoundationDB large fields in the upcoming release

The FoundationDB adapter also opens layout 3. The first committed
[large field](../../foundationdb/docs/storage.md#large-field-values) advances the
store marker from 2 to 3. Small writes alone do not trigger this transition.
Chunking is automatic. Inspect `store.storageLayout()` to check the persisted
marker. Older runtimes reject the new marker on open. Stop older processes
before upgrading a shared directory because the marker cannot protect an
already-open client. A failed transaction does not publish the marker.
Deleting the last large value leaves layout 3 active.
To roll back, restore a verified pre-upgrade copy with the matching runtime.
RocksDB, IndexedDB and the logical schema format are unchanged.

## Upgrade an existing store

1. Stop all writers and settle in-flight work. Keep a recoverable copy of the
   source, its model definitions and encryption keys. Finish pending application
   schema migrations using the source runtime.
2. Open a copy with the current release, compatible model definitions and the
   required field encryption providers. Let the format conversion finish before
   serving requests. A pending conversion must resume with its original inputs
   and intact checkpoint data, including any separate last-key or namespace
   inventory metadata. If an older runtime already entered backfill,
   finish the conversion with that runtime before switching, or start again
   from the original copy. The current converter records the expected staging
   count before it starts removing source rows. Complete any required index
   rebuild before cutover.
3. Verify current records, retained revisions and indexes. Restart cursors and
   subscriptions from a fresh snapshot. Active serialized schemas use
   `MultipleV2`, `NormalizeV2`, `TypedBranch` for typed branch indexes,
   `rowFormat: 2` on `Split`, and `coordinateFormat: 2` on `GeoHash`.
   Changed primary-key bytes require an explicit key and reference migration.

A failed conversion can require the original schemas or authoritative source
history. For example, some released collection counts do not distinguish a
deleted collection from an empty one, and surviving map entries cannot prove
all allocated IDs. Use the recovery guidance for
[RocksDB](../../rocksdb/documentation/migrations.md#released-storage-recovery-limits),
[FoundationDB](../../foundationdb/docs/migrations.md#released-storage-recovery-limits)
or [IndexedDB](../../indexeddb/docs/storage.md#incrementing-map-lifetime-metadata-and-opening-recovery).
An opening failure never authorizes manually adding or deleting a format marker.
An existing stamp with an unfinished upgrade checkpoint is also rejected.
Conflicting definitions with the same name inside a persisted schema bundle
stop opening before the source schema is used for a migration. Recover the
original definitions from a matching backup or another authoritative copy.

## Move to a clean store

Use portable backup and restore to populate a new, isolated destination in the
current format. Source and target model identities and key encodings must agree
or be explicitly mapped. Use a [history backup](history-backups.md) when you
need retained revisions, or a [state backup](state-backups.md) when current
values and known allocation maxima suffice. Verify the restored values,
revisions, indexes and next allocation IDs. Close and reopen the destination
before switching traffic.

The storage-format marker identifies the engine layout. Restore completeness
requires verification before cutover. Portable backup excludes transaction
receipts and replication positions. Resolve outstanding retries against the
source before switching. Records or revisions erased by hard deletion require
another authoritative source if they are in scope.

History exports use archive format 4. History restore accepts format 3 for
models without incrementing maps. Versioned maxima require allocation evidence;
the converter cannot recreate missing revisions.

## Opening maintenance

The current runtime still performs application schema migrations and rebuilds
derived indexes when needed. Existing per-model `maryk.storage/maintenance`
metadata records history and tombstone maintenance in RocksDB and FoundationDB,
and clock maintenance in RocksDB. Current-format stores also require current
codec markers on their persisted schemas. Transaction receipts and FoundationDB
log payloads retain their recorded encodings.

On opening, RocksDB and FoundationDB also recognize coverage written by the
older reader that missed keys in maps of collections. They treat this coverage
as incomplete even when it includes retained history.

Opening a model with missing or obsolete coverage clears its secondary-index
namespaces for the current retention mode, including rows left by retired
descriptors. It then rebuilds active indexes from primary records and retained
history before publishing coverage. Removing an index clears its current and
retained historical rows before publishing the changed model definition. Adding
that descriptor again rebuilds its namespace from the stored records.

RocksDB and FoundationDB also rebuild update-history coverage from retained
replication tombstones. This restores the exact key and revision for surviving
hard deletes. New hard deletes made with full retention and update-history
indexing disabled queue their key and revision with the delete. Re-enabling
the index moves those events into update history, even if the replication
tombstone was compacted or replaced. Older deletions whose only marker was
removed need an authoritative update log to recover.

The native stores now resolve retained historical tables during hard deletion
in current-only mode. Use a verified current-state export into a clean target
when old deletions already left unreachable history and the retention gap
precludes a complete historical export. For a RocksDB store with populated
legacy historical unique entries, finish the existing historical-unique
upgrade before hard deleting across that retained history.
