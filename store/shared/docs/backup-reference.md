# Portable backup reference

This page is for custom storage adapters, store implementations and limit tuning.
For normal use, start with [choosing a backup](backup-restore.md), then follow the
[state](state-backups.md) or [history](history-backups.md) guide.

## Formats and schema compatibility

| Format | Current version | Payload |
| --- | --- | --- |
| State records | 2 | Current values, keys, creation/update versions, soft-delete state and lifetime allocation maxima |
| State archive | 3 | Source definitions, dependencies, SHA-256 schema identities and state records |
| History | 4 | Retained creation and change history and versioned allocation maxima at a Maryk boundary |
| History archive | 1 | Embedded definitions, history format 4, chained checksums and per-model record and revision totals |

Readers require a supported format version. History format 3 is supported for
models without incrementing maps. State, history and native engine backups
have independent format versions.

Registered model names and major versions must match. Review minor/patch schema
changes too: matching major versions alone does not prove compatibility. State
and history replay reject unknown fields, including nested fields. A restore
requires compatible definitions or an explicit migration; it does not silently
adapt an arbitrary schema.

## State capture guarantees

`StateBackupDataStore` guarantees one stable view across every model, page and
allocation-counter read, plus atomic import of a state batch. Custom stores and
decorators must explicitly implement or forward it. Ordinary paginated scans do
not establish this guarantee.

| Backend | Capture scope |
| --- | --- |
| RocksDB | One pinned engine snapshot; later writes and hard deletes cannot alter it |
| Memory | Actor read scope that excludes writes during capture |
| IndexedDB | Actor exclusion plus a cross-context writer fence; no suspended native browser transaction |
| FoundationDB | Bounded native snapshots under one durable Maryk revision; a changed revision fails capture |
| Remote | One server-owned capture using the backing store's scope |

Finish migrations before capture. Every model is checked before the view is
pinned, and readiness is checked again while reading. Direct IndexedDB writers
that bypass Maryk's ownership protocol are outside its consistency guarantee.
FoundationDB's native lifetime still applies to each bounded read.

State chunks follow manifest model order and strictly increasing record keys.
The `allocations` map belongs to the records: retain it even when its references
point into currently absent parents. Visible values cannot reconstruct lifetime
allocation maxima after entries have been removed.

## Writer and reader contracts

Writers must keep partial output private and publish it durably and atomically
only when `complete()` succeeds. During state capture, a callback that calls the
source can wait on its own read scope. Keep callbacks bounded and
cancellation-aware, and discard failed output. Cancelling a local capture signals
its worker even while the caller runs cleanup. If cancellation races with a
publication already in progress, check the destination for a completed archive
before deciding whether to retry.

`StateBackupArchiveWriter` encodes contextual protobuf records inside bounded
binary frames. Chained SHA-256 checksums, a required completion frame and EOF
checks reject corruption, truncation, reordered frames and trailing content.
The `MARYK-STATE-3` envelope contains one schema frame per model in manifest
order before the first record frame. Each frame carries the schema codec
marker, the same definition identity used by migrations, the root model
and its dependencies. Each frame payload is limited to 2 MiB. All schema
frames together may contain up to 32 MiB of payload. A failed export must
be discarded. The record format and allocation encoding remain at version 2.

`openStateBackupArchive` can recover the definitions directly from v3.
Pass the original registry for typed decoding or to read a v2 archive.
Set `format = StateArchiveFormat.V2` on `StateBackupArchiveWriter` for consumers
that still require the older envelope. When `restoreState` receives an archive reader,
it checks the source definitions against the target before reading records.
See [state backup requirements](state-backups.md#requirements) for why the
source definitions matter. Checksums detect corruption but do not authenticate the archive.
Storage, compression, encryption, scheduling and retention belong to the caller.

State and history readers are consumed once. Invoke and await the consumer
sequentially during `read`, propagate its failures, and verify the complete
archive before returning. Restore rejects overlapping or late calls and remembers
consumer failures even if the reader catches them. Only the reader can detect
that a transport stopped sending chunks early. Exported
values are detached from backend buffers; restore detaches and bounds input before
replay. Custom transports must preserve all record metadata and allocation maps.

History adapters implement `DataStoreBackupWriter` / `DataStoreBackupReader`.
They must provide their own durable storage and integrity checks. Export rejects
missing creation history, conflicting or unordered revisions, and revisions
outside its snapshot boundary. When the persistent store has an update-history
index, export also checks that events for retained lifetimes through the cutoff
have primary history. This adds a verification pass to history export and can
detect missing intermediate revisions even when replay reproduces the latest value.

## Resource limits

| Operation | Default / ceiling |
| --- | --- |
| State export batch | 250 records; configurable up to 1,000 |
| State chunk | At most 1 MiB of records plus allocation metadata, including any single record |
| History export per record | 10,000 retained versions by default; configurable through the export overload |
| History restore staging | 64 MiB and 100,000 records by default; configurable with `DataStoreRestoreOptions` |
| History replay group | At most 1 MiB and 1,000 record versions, further limited by backend capabilities |

State capture checks the full atomic replay request before publishing a chunk
and splits batches where possible. A single oversized state record fails. History
replay cannot split a complete source-version group. `maxReplayBytes` defaults to
8 MiB for API compatibility, but does not override the common or backend ceilings.
Backend transaction/work limits can still reject a batch atomically at execution.

State restore streams batches without whole-archive staging. History restore
stages each reader once and replays groups in global source-version order. It
releases old unique claims and validates final ownership inside each transaction,
so transfers and cyclic swaps do not depend on record order. The history
preflight checks apparently absent archive keys for primary rows and malformed
replication tombstones before applying any archive group. It also rejects an
archived creation at or before a retained target deletion when the target
supports creation-version verification. A later creation may reuse that key.
When an archive and target have different creation versions for the same key,
merge can skip the archive's record only if every archived revision and allocation
predates the target's creation. Overlap, including at the creation version,
causes the merge to fail before replay.
For a populated history merge, preflight checks unique ownership over the
retained source and target histories. It also catches an older archived
interval that would conflict with an installed current owner during replay.
Target history reads project the schema roots that can hold unique values.

Custom history targets must implement `VersionedRestoreDataStore`; unsupported
targets fail before replay. Remote negotiates the equivalent server capability.
Neither restore is globally transactional, and neither resumes an old replication
lineage or rewinds external consumers.

## Related references

- [Remote state transport](../../remote/docs/protocol.md#state-archive-transport): framing, limits, permissions and cancellation.
- [RocksDB recovery](../../rocksdb/documentation/backups.md): physical backups and engine metadata.
- [FoundationDB recovery](../../foundationdb/docs/backups.md): cluster user-keyspace recovery and validation.
