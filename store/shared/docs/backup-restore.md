# Backup and restore

Start here to choose a backup. Use an engine backup to recover a complete database,
or a portable backup to move application data between compatible Maryk stores.

## Which backup should I use?


```mermaid
flowchart TB
    accTitle: Choose a recovery or data-transfer backup
    accDescr: Recover a complete engine with its native tools. For portable application data, choose state backup for current records or history backup for retained revisions.
    Goal{"What do you need to recover?"}
    Goal -->|"Complete database or deployment"| Native["Native engine backup tools"]
    Goal -->|"Portable application data"| Revisions{"Need earlier retained revisions?"}
    Revisions -->|No| State["Portable state backup"]
    Revisions -->|Yes| History["Portable history backup"]
```

| I need to… | Use | Read next |
| --- | --- | --- |
| Recover a RocksDB database | Native RocksDB backup | [RocksDB recovery guide](../../rocksdb/documentation/backups.md) |
| Recover a FoundationDB deployment | FoundationDB's backup tools | [FoundationDB recovery guide](../../foundationdb/docs/backups.md) |
| Save current records or transfer them to another backend | Portable state backup | [State backup guide](state-backups.md) |
| Preserve and restore earlier record revisions as well | Portable history backup | [History backup guide](history-backups.md) |

Native backups preserve engine state. Portable restore rebuilds application
records and indexes; it does not clone the engine's operational metadata.

## Where do portable backups work?

| Store | State backup | History backup |
| --- | --- | --- |
| Memory (`InMemoryDataStore`) | Yes | Yes |
| IndexedDB (browser storage) | Yes, with atomic support | Yes, with atomic support |
| RocksDB | Yes | Yes |
| FoundationDB | Yes, with a stable datastore revision during capture | Yes, with an application-coordinated Maryk snapshot version |
| Remote | Yes, with a compatible server and backing store | Yes, with compatible snapshot and restore capabilities |

Remote inherits its backing store's limits. Check `supportsStateBackup` before
using state backup; an older remote server reports it as unsupported.

## State or history?

| | State | History |
| --- | --- | --- |
| API | `backupState` / `restoreState` | `backupHistoryArchive` / `restoreHistoryArchive`, or `backup` / `restore` for custom formats |
| Saves | Current records, including soft deletes | Current and earlier retained values |
| Source `keepAllVersions` | Either setting | Must be enabled before writes |
| Target `keepAllVersions` | Must be disabled | Must be enabled |

Choose state unless you need earlier revisions. Keeping creation/update versions
in a state backup does not recreate those earlier values.

## Before restoring

Restore into a new, isolated target with compatible model definitions. Read the
whole archive, check the recovered data, and only then switch application traffic.
A failed restore can leave earlier batches applied: discard that target and retry.
Built-in portable decoders reject unknown fields rather than silently discarding
archive data.

Use `restoreAndPublish` to enforce the order of operations. The application
provides the storage and routing operations. For example, with a state archive
and an independently recorded source count, use

```kotlin
restoreAndPublish(
    createIsolated = { createFreshStore() },
    restore = { it.restoreState(reader) },
    validate = { store, result ->
        check(result.records == expectedRecords)
        verifyKnownRecords(store)
    },
    discard = { closeAndDeletePrivateStore(it) },
    publish = { switchToValidatedStore(it) },
)
```

Restore, validation or cancellation failure before publication triggers
`discard`. Once `publish` starts, it owns the target even if it throws.
Use an atomic switch and reconcile an uncertain outcome before deleting
either store. The switch can succeed even if its acknowledgement is lost.

Protect backup storage and transport as production data. Keep encryption keys
separately, store recovery copies off-device, and rehearse restores. Portable
backup scheduling, retention and durable output storage belong to the application.

For adapter contracts, consistency details and resource limits, see the
[portable backup reference](backup-reference.md).
