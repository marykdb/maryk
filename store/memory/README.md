# Maryk Memory Store

Use Memory to try a model or test a request without a database service.
Each open store owns its data and processes requests serially on the shared CPU
dispatcher. Closing the store discards its records and transaction receipts.

## Getting started

Add `io.maryk:maryk-memory` with the same version as the other Maryk dependencies.
This program creates one note and reads it back by its generated key.

```kotlin
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore

object Note : RootDataModel<Note>() {
    val message by string(index = 1u)
}

suspend fun main() {
    InMemoryDataStore.open(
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

The program prints `Hello Maryk`. The `use` block closes the store even if the
request fails. To keep the note across runs, see the equivalent
[RocksDB example](../rocksdb/README.md#quick-start).

## Limitations

Decoded cells retain the same precision as persistent storage: Time and
DateTime use their declared precision, GeoPoint uses seven decimal places,
Decimal uses its declared scale, and Float32 uses 32-bit precision on every
target. This also applies to collection members, typed values, allocation
results and packed value objects. Enum cells resolve their stored numeric ID.
Replacements with the same stored values remain no-ops.

## Options

| Option | Behavior |
| --- | --- |
| `keepAllVersions` | Keep historic values/indexes/uniques for `toVersion`, changes, and history queries. |
| `keepUpdateHistoryIndex` | Keep the update-history index used by newest-first historical pages. `ScanUpdates` may use this index to select records, but its emitted synchronization events remain chronological. |

`getUpdateHistory(key, ...)` and `scanUpdateHistory(...)` require both options
and return finite, newest-first pages using `UpdatesResponse.nextCursor`.
The limit counts record-version entries; change entries contain selected deltas.
Memory retains archived hard-deleted records and can evaluate deletion filters
against their pre-delete state. Persistent engines cannot evaluate such filters
after those values are erased. See [history paging](../../core/docs/query.md#getscan-update-history).


## Serializable transaction scopes

Memory replays into private copies and publishes the copies and receipt together. A fresh revision token also detects a restarted Memory backend. Receipts survive only for the lifetime of the store.

The [shared contract](../../core/docs/query.md#serializable-transactions) describes
read-your-own-writes, savepoints, conservative revision conflicts, deadlines and
commit resolution.


See [store behavior](../shared/docs/store-behavior.md) for staged Checks, typed
child mutations, unique ownership, replication and value ownership. For optional
SQL queries, follow the [SQL guide](../../sql/README.md).

## Portable backup and restore

Use `backupState` / `restoreState` for current application data without requiring
source history. Use `backup` / `restore` when retained revisions must survive;
that mode requires history on source and target. A state restore target must be
isolated, empty and history-disabled. See the [shared backup guide](../shared/docs/backup-restore.md)
for examples, consistency rules, backend support and native alternatives.

## Projection reads

Narrow scalar projections can skip unselected collection data in current and
historical Gets and Scans, including creation snapshots in change and update
scans. Eligible current multi-key Gets can also reuse decoded
repeated records. Each result retains independent mutable containers; filtering,
ordering and version metadata are preserved. See the shared
[cache and ownership rules](../shared/docs/store-behavior.md#decoded-value-cache).

## Historical index ordering

Historical index reads use version order even when replication delivers
different records' histories out of order. The latest historical claim wins;
equal versions retain applied order.
A release identifies its owner by key and creation version, so an earlier owner's
release cannot clear a replacement's historical claim. Current uniqueness checks
continue to use the successfully applied owner independently of historical order.

Point lookups over reordered histories scan directly for the first eight reads.
Further lookups prepare an ordered view; consumers that enumerate an ordered
history prepare it immediately. This adds sorting work and index metadata while
sharing record payloads. Already ordered histories do not need that extra view.
Preparation allocation also includes temporary work, so it is not the retained
view size.
