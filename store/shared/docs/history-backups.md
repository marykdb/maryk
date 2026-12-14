# Portable history backups

Use a history backup when earlier record revisions must remain queryable after
restore. For current records or backend transfer without earlier revisions, use
[state backup](state-backups.md).

## Requirements

- Enable `keepAllVersions` on the source before data is written. Enabling it later
  cannot recreate missing history.
- RocksDB and FoundationDB record writes made with history disabled. When the
  marker is present, opening those records with full history requires an explicit
  migration to a verified baseline. Earlier unretained intervals may predate the
  marker, so verify the source's retention history before exporting it.
- Open an isolated target with compatible models and `keepAllVersions = true`.
  By default, the addressed target models must be empty. RocksDB, FoundationDB
  and IndexedDB also check primary data and retained history for records missing
  from the directory before reading the archive. The remote client requires a
  server that advertises this check for default history restore.
- Coordinate hard deletion and replay of earlier revisions with the entire
  backup. Both can alter the history below a captured cutoff.

## Export and restore

For a portable binary file, supply a private output and a reader that returns
up to the requested byte count, with an empty array at end of file.

```kotlin
source.backupHistoryArchive(
    writeBytes = { output.append(it) },
    publish = { output.syncAndPublish() },
)
val restored = target.restoreHistoryArchive { input.readUpTo(it) }
```

The application owns durable publication and removal of failed private output.
The archive embeds the source definitions. Restore requires matching schema
identities and an empty destination for each included model. It checks chained
SHA-256 checksums, per-model record and revision totals, a completion frame and
end of input before replay. A record frame including its allocation history
must fit in 64 MiB. The total staged restore also has a separate limit in
`DataStoreRestoreOptions`. A replay failure can leave a partial target.

### Custom formats and merge

Existing applications can keep their `DataStoreBackupWriter` and
`DataStoreBackupReader` implementations. Use these adapters for custom
formats, compatible schema changes or merge. Keep output private until
`complete()` succeeds and make the reader reject incomplete or corrupt input.

With an open source, target and those application-owned adapters:

```kotlin
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore

val manifest = source.backup(historyWriter)
// Later, open a reader for the completed archive.
val result = target.restore(historyReader)
```

Keep the target unavailable to application traffic until restore finishes and
application validation succeeds. Verify current values, historical reads, indexed
queries, soft deletes and unique constraints before switching to it.
Start fresh update-history scans on the restored store. A cursor depends on a
verified history window held by the store instance that issued it.

To recover stale historical unique ownership in an affected FoundationDB or
IndexedDB store, export a portable history backup at an authoritative snapshot
and restore it into a fresh store with `keepAllVersions = true`. Replay rebuilds
ownership from the retained record revisions. Byte-for-byte recovery preserves
existing index rows. Revisions already erased, pruned or never captured remain
unavailable.

FoundationDB, RocksDB and IndexedDB cross-check the record directory against
retained primary evidence before scanning. A detected gap stops publication
even when the historical scan would return no record at all.
IndexedDB also cross-checks retained snapshots and change-log entries in both
directions, then verifies that each change reproduces its intermediate snapshot.
A capture checks the ordered keys, complete archived histories, and allocation
evidence again before publication when the source changed or lacks
transaction support. The inventory check detects a replacement with the same key, revision
numbers and final value. Writes above the cutoff can coexist with export.
If writes overlap a verification pass on a transactional store, retry the capture.

An adapter that advertises transactions must supply a revision on each probe.
Each continuation cursor must identify the last key returned. The next page
starts strictly after that key. If a probe fails, a cursor skips ahead or a row
exceeds the cutoff, discard the private output and investigate the adapter
before retrying.

Restore replays complete source-version groups atomically, including groups across
models. Before replay starts, it checks creation values and keys and rejects
incompatible source property definitions when the reader supplies them. Each
group still commits separately. If any later group fails, discard the partial
target and start again.

The history exporter limits each record to 10,000 revisions and 64 MiB of
serialized revision payload by default. Supply `maxHistoryVersionsPerRecord`
and `maxHistoryBytesPerRecord` when a larger record must be exported. Export
chunks also target the smaller of 64 MiB and the configured record byte limit,
using a conservative estimate that includes allocation evidence. A record that
exceeds the chunk target is emitted by itself. The export can assemble one chunk
from multiple bounded source pages. FoundationDB retries smaller history pages
while retaining a checked overlap. Its read budget must fit that overlap and
the next revision. Restore merges the ordered
revisions of staged records one source-version group at a time. It checks every
group before applying the first one. The staging and atomic replay limits still
apply.

The default restore requires empty target models. In Memory, retained
hard-deleted lifetimes count as existing history even when current queries find
no records.

Each submitted group is copied for replay. Its keys and source version must
match the original group. A change to the caller's copy after submission cannot
change what the datastore replays.

Merge mode (`requireEmpty = false`) still requires an isolated target. Before
replay, it checks the staged archive against the creation revisions of overlapping
keys, including soft-deleted records. A newer archived revision can update an existing key only when both
records have the same creation revision. For that lifetime, the target must
contain every overlapping archive revision with matching values, deletion state,
and any archived allocation metadata. Restore rejects a conflict before it
replays any records. An older record lifetime already superseded by the target
is skipped. An archive with a newer creation revision for an existing key is
rejected even if the target has a later edit. Before replaying a merge that
introduces or extends unique ownership, the restore compares the affected
models' retained histories. Overlapping ownership is rejected before any
version group is written. A release and acquisition at the same revision
form a single boundary and can be merged. The preflight also rejects a backdated
interval if replaying it would temporarily duplicate a current owner.

A Remote merge needs Get permission for the archived models. It also needs
GetChanges for archived allocation history, and Scan and GetChanges on models
where the merge introduces or extends unique ownership.
RocksDB, FoundationDB and IndexedDB check archived keys missing from the record
directory against primary data and retained history before replay begins.
Memory, RocksDB, FoundationDB and IndexedDB check the last retained hard deletion for a
missing key, including after tombstone compaction. To recreate that key, the
archived creation must be newer than the deletion. Every
atomic restore group checks again before creating a record at an apparently
unused key. Remote merge negotiates this check with the server and stops before
replay if an archived key appears absent and the server cannot verify it.

An accepted replicated update can advance a record's revision without changing
any fields. Keep these revisions as entries with an empty change list. They prevent
older updates from overwriting restored values, including after a restore to an
explicit cutoff. A source that retained only the live revision can supply that
terminal revision when it is inside the cutoff and the archived state agrees.
When the live record has advanced past the cutoff, the exporter checks its
historical snapshot at the cutoff. A mismatch stops the export before publication.
The exporter also checks that replaying the archived changes reproduces the
record's values and deletion state at the cutoff, even when the final revisions
match.
Earlier unrecorded revisions and incomplete archives require a source event log
or a verified backup with the missing evidence.

History archive format 4 carries record revisions and allocation maxima
by source revision. An ID issued and removed within one transaction is still
part of the allocation history. The format restores that maximum in the same
transaction as the rest of the source revision. Replay checks the creation
revision and installs allocation metadata only for records eligible to apply
that source revision. For each record of a model
with incrementing maps, persist its allocation entry in `DataStoreBackupChunk`,
including an empty entry when it has no allocations before the cutoff.
When the cutoff includes the live revision, persistent stores also verify that
the recorded allocation history accounts for the live counters.

Format 3 remains readable for models without incrementing maps. For affected
legacy archives or persistent records with unversioned counters, supply
independent evidence of which IDs were issued at each relevant revision before
creating a format 4 archive. The exporter refuses old counters without
versioned coverage. If only the current state is needed, a state backup can
carry the current counter to a target opened with history disabled.

Upgrade every process that can write to a persistent source before relying on
the new versioned allocation evidence. A history export through Remote also
requires the updated allocation endpoint on the server. Use portable history
backup and restore for models with incrementing maps, including when working
from the App.

## Choosing a snapshot version

Memory, RocksDB and IndexedDB can capture their own authoritative Maryk boundary.
RocksDB and IndexedDB persist reserved boundaries across reopen.
Remote negotiates that ability with its backing store. If automatic capture is
unavailable, export fails rather than combining reads from different points in time.

FoundationDB requires an explicit Maryk version obtained through your application's
cluster coordination. A process-local clock is not sufficient. Pass that boundary
when exporting:

```kotlin
source.backup(historyWriter, snapshotVersion = authoritativeMarykVersion)
```

`authoritativeMarykVersion` is an exclusive boundary in Maryk's version space.
The archive includes revisions strictly below it. To include revision `v`, supply
a coordinated Maryk version greater than `v`. The boundary itself can be
`ULong.MAX_VALUE`. Each archived record and allocation revision must still fit
the supported replay clock range.
FoundationDB engine read versions
use a separate clock. If you cannot establish that boundary, use
[FoundationDB's native recovery tools](../../foundationdb/docs/backups.md)
or a [state export](state-backups.md) that fits its capture window.

## Size limits

History restore stages and validates the input before replay. Its defaults are
64 MiB of serialized input and 100,000 staged records. `DataStoreRestoreOptions`
can adjust those staging limits. Export defaults to at most 10,000 retained
versions per record; `batchSize` limits records per chunk, not one record's history.

A complete source-version group must fit the backend's atomic limits and the
common limits of 1 MiB and 1,000 record versions. A group cannot be split. Raising
staging limits does not raise that replay ceiling. See the
[reference](backup-reference.md#resource-limits) before tuning large restores.

## Using Remote

Both peers and the backend must support atomic version-group restore. Source
snapshot capture also requires a compatible server, unless the application supplies
an authoritative boundary. Upgrade missing capabilities instead of falling back to
individual update requests.

Remote negotiates the backing store's history coverage check. Upgrade both
peers to use it over HTTP. It uses the same model-level Scan and GetChanges
permissions as the history export.

A lost HTTP acknowledgement may follow a committed group. Restore into a
disposable target and restart after an uncertain outcome. See
[remote history restore](../../remote/docs/client.md#atomic-backup-restore) for
permissions and transport behavior.
