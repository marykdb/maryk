# Maryk RocksDB Store

An embedded Maryk data store backed by [RocksDB](https://rocksdb.org), supporting
JVM, Android, Apple platforms, Linux, Windows and Android Native through the
`rocksdb-multiplatform` bindings.

## Quick start

Add `io.maryk:maryk-rocksdb` with the same version as the other Maryk dependencies.
This example writes one note to disk and reads it back using the key returned by the add.

```kotlin
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.rocksdb.RocksDBDataStore

object Note : RootDataModel<Note>() {
    val message by string(index = 1u)
}

suspend fun main() {
    RocksDBDataStore.open(
        relativePath = "notes.db",
        dataModelsById = mapOf(1u to Note),
    ).use {
        val note = Note.create { message with "Hello Maryk" }
        val added = execute(Note.add(note)).statuses.single()
        check(added is AddSuccess) { "Add failed: $added" }
        val result = execute(Note.get(added.key))
        println(result.values.single().values { message })
    }
}
```

The program prints `Hello Maryk`. Each run adds a note with a new key.
`notes.db` is a directory relative to the process working directory. When choosing
a nested path, create its parent directories first. Keep model IDs stable across
reopens. The `use` block releases the lock and native resources. Close the store
before opening the same directory in another process.

The defaults retain history and use a shared 64 MiB cache, 10-bit Bloom filters,
automatic index search for bytewise families, and LZ4/Zstandard compression.
Opening a store can run an application schema migration or a supported
[storage format upgrade](../shared/docs/storage-format-upgrades.md).

By default, ordinary writes can succeed before the operating system has
synced the write-ahead log to storage. Pass
`writeDurability = RocksDBWriteDurability.SyncWal` to `open` to request a sync
on each commit. See [write acknowledgements](documentation/configuration.md#write-acknowledgements)
for the tradeoffs and [RocksDB backups](documentation/backups.md) for recovery.

## Guides

| Task | Guide |
| --- | --- |
| Tune memory, filters, compression, caches or logging; inspect diagnostics | [Configuration and tuning](documentation/configuration.md) |
| Configure history, page revisions or use transactions | [History and transactions](documentation/history-and-transactions.md) |
| Encrypt sensitive properties and manage key ownership | [Field encryption](documentation/encryption.md) |
| Upgrade storage or migrate model definitions | [Migrations and upgrades](documentation/migrations.md) |
| Check and repair missing secondary index entries | [Secondary index verification and repair](../shared/docs/migrations.md#secondary-index-verification-and-repair) |
| Create and restore physical recovery backups | [RocksDB backups](documentation/backups.md) |
| Transfer data between storage backends | [Portable backups](../shared/docs/backup-restore.md) |
| Understand the implementation | [Architecture](documentation/architecture.md) and [storage layout](documentation/storage.md) |

For request examples, see [reading and writing](../../core/docs/query/reads-writes.md).
Expose a store through the [Remote Store](../remote/README.md), or add
[SQL queries](../../sql/README.md) when needed.
