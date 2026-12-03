# Native RocksDB backups

Use `RocksDBBackupRepository` to recover a complete RocksDB store, including its
indexes, Maryk metadata and whatever history it retains. It works with or without
`keepAllVersions`. For backend transfer, choose a [portable backup](../../shared/docs/backup-restore.md).

## Before starting

- Create a writable repository directory outside the live database tree.
- Finish schema and index migrations before backing up.
- Use paths without supplementary Unicode characters, such as emoji, on JVM and
  Android. Those paths are rejected because of RocksDB JNI path encoding.
- Windows Native supports valid Unicode paths, including emoji, with the
  `rocksdb-multiplatform` 11.8.1.1 binding.
- Keep the original encryption keys separately; they are not included in a backup.

An open repository owns an exclusive filesystem lock. Close it after use, and do
not delete `.maryk-backup.lock` or modify repository files yourself. A leftover
lock file after a crash is harmless; the operating system releases the lock.

## Create and retain backups

The example assumes `store` is open and `/data/backups/accounts` already exists.

```kotlin
import maryk.datastore.rocksdb.RocksDBBackupRepository

val backups = RocksDBBackupRepository.open("/data/backups/accounts")
try {
    val backup = backups.createBackup(store)
    println("Created backup ${backup.id}")
    // Retain recovery points only after the new backup succeeds.
    backups.purgeOldBackups(keep = 7)
} finally {
    backups.close()
}
```

Ordinary writes may continue during capture. The default flush includes writes
made with WAL disabled. Backups are durably synced; retention runs only when
requested. Repeated backups share unchanged SST files, so the reported backup
size is its logical size, not newly allocated disk space.

Use `store.close()` and repository `close()` for cleanup. They wait for active
backups and datastore workers. The synchronous `store.closeResources()` drains
the workers and rejects calls during a backup or snapshot reservation. Call it
from outside the datastore's own callbacks. Native backup calls are blocking
and do not promise immediate coroutine cancellation.

## Restore into a new directory

Choose `recoveryBackupId` from `backups.backups()` for the recovery point you need.
The destination must not exist, even as an empty directory; its parent must exist. The repository and destination must not contain
one another. Use compatible Maryk/RocksDB versions, model registrations and codecs.

```kotlin
import maryk.datastore.rocksdb.RocksDBDataStore

val backups = RocksDBBackupRepository.open("/data/backups/accounts")
try {
    val restored = backups.restoreBackup(
        id = recoveryBackupId,
        destination = "/data/recovery/accounts-checked",
    )
    val recoveredStore = RocksDBDataStore.open(
        relativePath = "/data/recovery/accounts-checked",
        dataModelsById = accountModels,
        keepAllVersions = restored.keepAllVersions,
        keepUpdateHistoryIndex = restored.keepUpdateHistoryIndex,
        // Supply the original fieldEncryptionProvider if the data uses it.
    )
    try {
        recoveredStore.verifyStorageChecksums()
        // Check known records, indexed queries and application invariants.
    } finally {
        recoveredStore.close()
    }
} finally {
    backups.close()
}
```

`accountModels` is the original application's model map. Restore checks file
checksums and the embedded Maryk metadata, then restores the matching
`MARYK_META.yml`. It does not switch the application or migrate its schema.
Validate the recovered store before changing application configuration.

Maryk creates a sibling guard named `.<destination>-maryk-restore-incomplete`
before claiming the destination directory. If a normal open has already claimed
the directory, the restore removes its guard and leaves the database available.
Once the restore claims the directory, it keeps the guard and may also retain
a `.maryk-restore-incomplete` directory inside the destination on failure.
Either guard blocks normal opening. Restore waits for its copy workers to stop
before it returns a failure. Retry into another absent path. Confirm that a
guarded destination contains only failed restore output before discarding it.

## Check recovery and keep an off-device copy

`backups()` lists backups with supported, readable Maryk metadata.
`unreadableBackupIds()` lists other engine-readable backups, and
`corruptedBackupIds()` reports structural corruption known to RocksDB. One bad
backup does not block healthy recovery. Empty error lists are not a full
checksum verification: rehearse an actual restore and run `verifyStorageChecksums()`.

Use `deleteBackup(id)` or `purgeOldBackups(keep)` for retention. Purging
checks the newest candidates with temporary restores before deleting older
backups. Checksum failures and unreadable metadata are excluded from the
requested number of recovery points. Leave room for one temporary restored
database in the repository's filesystem.

Copy the complete repository off-device while its owner is closed or quiescent.
Keep shared files and metadata together. The API needs a writable local directory;
copy read-only recovery media to a writable working directory first. A same-disk
backup protects against application mistakes, but not disk loss. Protect stored
bytes as production data, including any retained historical plaintext.

## Advanced options and compatibility

`RocksDBBackupOptions` controls throughput and background work; tune it against
foreground traffic and disk capacity. `flushBeforeBackup = false` may avoid a
flush, but is safe only when every relevant write uses the WAL. A checkpoint can
be useful for a fast local clone, but shared storage does not protect against
disk loss. See the [upstream backup guide](https://github.com/facebook/rocksdb/wiki/How-to-backup-RocksDB)
for engine-level options.

The embedded Maryk metadata must fit the engine's 1 MiB application-metadata limit;
oversized or invalid metadata is rejected before capture. Native restore requires
compatible custom comparators and codecs and does not promise downgrade
compatibility. Windows currently has weaker directory-entry durability because
the file abstraction does not expose directory syncing there.

## Upgrading Windows Native stores

Older bindings could place files in a legacy-encoded lookalike directory when a
path contained non-ASCII characters. The UTF-16 filesystem fix does not relocate
those files. Preserve the original directories before upgrading. Locate the
actual database containing `CURRENT`, its referenced manifest and matching Maryk
metadata; do not rename files individually or merge lookalike directories.

Open the identified store with compatible models and caller-owned `DBOptions`
using `setCreateIfMissing(false)` and `setCreateMissingColumnFamilies(false)`.
Check known records by their original keys before allowing application writes.
Maryk does not search alternate encodings or silently create a replacement during
this recovery check. Close the options after the store closes.
