# Portable state backups

Use a state backup to save current records or move them between compatible Maryk
backends. It preserves record IDs, values, creation/update versions, soft deletes
and incrementing-map allocation counters. Earlier revisions are not included.

For engine recovery or retained history, start with [choosing a backup](backup-restore.md).

## Requirements

- Check `source.supportsStateBackup`. Built-in local stores support it; Remote
  requires compatible client, server and backing-store capabilities.
- Finish schema and index migrations before exporting.
- Open a new target with compatible models and `keepAllVersions = false`.
  Its addressed models must be empty, including soft-deleted records.
  Local RocksDB, FoundationDB and IndexedDB also check for primary data
  missing from an apparently empty target's directory before reading the archive.

Source history can be enabled or disabled. The export includes all registered models.
Every registered model needs a unique name. New binary archives (v3) contain
the source definitions, dependencies and their schema fingerprints. The
reader resolves these definitions before decoding data. Give the reader
directly to `restoreState` so Maryk can check every model against the target,
including empty models, before importing any record. A compatible target
can use different model IDs or add optional fields.

For a custom reader, Maryk checks the definitions carried by each batch as it
arrives. Later errors can still leave earlier batches in the target.

## Create a backup

Maryk provides the binary archive encoder; your application provides durable byte
storage. In this example, `source` is an open datastore and `privateOutput` is your
storage adapter. Keep partial output private and publish it atomically on success.

```kotlin
import maryk.datastore.shared.StateBackupArchiveWriter
import maryk.datastore.shared.backupState

val writer = StateBackupArchiveWriter(
    dataModelsById = source.dataModelsById,
    writeBytes = { bytes -> privateOutput.append(bytes) },
    publish = { privateOutput.syncAndPublish() },
)
source.backupState(writer)
```

The default batch is 250 records, with at most 1 MiB of records and allocation
metadata per chunk. A single record must also fit. `DataStoreStateBackupOptions`
can adjust the batch size up to 1,000 records or lower the byte limit. The export
reads at most 16 records per page and reduces the page size after seeing large
records. A chunk can include records from several pages. An oversized record
fails before publication.

## Restore and switch

Here, `target` is the empty, history-disabled datastore opened above and
`input` is your archive reader. Its `readUpTo` returns up to the requested byte count,
including short reads, and an empty array only at EOF.

```kotlin
import maryk.datastore.shared.openStateBackupArchive
import maryk.datastore.shared.restoreState

val reader = openStateBackupArchive { maximumBytes -> input.readUpTo(maximumBytes) }
val result = target.restoreState(reader)
```

For an older v2 archive, use
`openStateBackupArchive(archivedSourceModels) { input.readUpTo(it) }`.
Keep those original definitions with every v2 backup. A v2 archive only
identifies each model by name and major version. Substituting the target
registry can silently reinterpret signed values as unsigned. With a v3
archive, the same overload checks the supplied registry against the saved
fingerprints. Older readers need a v2 export or an upgrade before reading v3.
To write for a v2 reader, import `maryk.datastore.shared.StateArchiveFormat`
and pass `format = StateArchiveFormat.V2` to the writer above. Test the restore
on the oldest reader you still deploy. The format is selected when writing,
so keep a v2 copy until every recovery environment can open v3.

Remote state restore requires a server that can verify that every addressed model
is empty before the client reads the first archive batch.

Keep application traffic away from the target until restore and application
validation succeed. Check known records, counts, indexed queries and unique
constraints, then switch to the recovered store.

Each batch commits atomically, including allocation counters and original version
metadata. The whole archive is not one transaction. On failure, discard the target
and retry into a new one; do not merge a retry into the partial result.

## Capture limits that affect operation

An export uses one consistent view across all models and pages. Memory and
IndexedDB can delay writes while exporting; keep the destination fast. Never
execute requests against the source from a writer callback, because the callback
can end up waiting on its own export.

FoundationDB reads each bounded page from a fresh native snapshot and checks the
same durable Maryk revision throughout the capture and before publication. This
allows a quiescent export to span multiple native snapshot windows. An intervening
Maryk mutation fails the export with `FoundationDBStateBackupChangedException`;
discard the unfinished output and retry while writes are quiescent. Each page
still has the normal read-byte and snapshot-age limits. If a page reaches the
read-byte limit, the capture retries with fewer records. A single record over
the limit fails capture. Direct native writes
outside Maryk's storage contract are not covered by the revision fence. Use
[native FoundationDB backups](../../foundationdb/docs/backups.md) for online
recovery while application writes continue.

RocksDB, FoundationDB and IndexedDB cross-check current primary storage with
the metadata used to enumerate records. A detected inconsistency fails capture
before the archive is published. Recover the primary metadata before retrying.

The archive verifies checksums and completion. Checksums do not authenticate a
backup against deliberate replacement, and exported values may be decrypted.
Protect the archive and transport; discard incomplete output.

## Using Remote

The same calls work with `RemoteDataStore`. Export runs one capture on the server;
restore sends bounded batches to the backing store. Upgrade both peers when the
state capability is unavailable. FoundationDB's revision fence and per-page limits
still apply.

The server requires `StateBackup` permission for every exported model, and
`StateRestore` plus the relevant `ProcessUpdate` permissions for import. Ordinary
query access alone does not grant backup access.

Closing the remote store cancels its state operations and leaves an externally
supplied HTTP client open. Cleanup is best effort if the network is unavailable.
An interrupted restore response may follow a committed batch: discard the target
and restart instead of retrying that batch blindly. An interrupted export must
also restart; it does not resume automatically.

See [remote client recovery](../../remote/docs/client.md#state-backup-and-restore)
for connection behavior and the [protocol reference](../../remote/docs/protocol.md#state-archive-transport)
for wire details. Custom writers and store adapters should read the
[portable backup reference](backup-reference.md).
