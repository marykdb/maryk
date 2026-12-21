# Maryk + FoundationDB: Storage Layout

Maryk groups each model's records, indexes and metadata under a configurable
FoundationDB directory. Each subspace reserves a distinct key prefix. For example,
a read by key can look up the creation version in `keys` and fetch the requested
fields from `table`, without reading old revisions.

## Current values and retained history

The current value of a field includes its revision. With `keepAllVersions`,
Maryk also writes a historical entry with an inverted revision suffix. This
puts the most recent version of a field first in a forward scan. The separate
`update_history` index orders changes across records. See
[Update History](#update-history) for which requests use it.

### Store metadata directory

In addition to the per-model directories, the store reserves a shared directory at `['__meta__', 'models_by_id']`. It keeps a simple map from model id to model name so the datastore can verify that the configured `dataModelsById` matches what was previously persisted before touching any model data. Entries are stored as:

- **Key:** directory prefix + 4-byte big-endian model id.
- **Value:** UTF-8 encoded model name.

The dedicated directory already isolates this metadata, so no extra prefix byte is required.

## Directory (Subspace) Layout

Per DataModel (e.g. `Log`, `Person`) we create these subspaces:

| Subspace | Contents |
| --- | --- |
| `meta` | stored schema and migration state for the DataModel. |
| `keys` | existence + creation version per object key. |
| `table` | latest property values per object key, plus a small “latest version” marker per key. |
| `unique` | latest unique constraints (per unique property or composite). |
| `index` | latest secondary indexes. |
| `replication_tombstones` | Hard-delete revisions used to reject older replicated writes for an absent key. |

If `keepAllVersions = true`, we also create historic subspaces:

| Historic subspace | Contents |
| --- | --- |
| `table_versioned` | all historical values per object key. |
| `unique_versioned` | historic unique entries (tombstones and key snapshots). |
| `index_versioned` | historic index entries (tombstones and value snapshots). |

If `keepUpdateHistoryIndex = true`, we also create:

- `update_history` – engine-level update history entries ordered by change version.

All of the above are regular FDB subspaces created via the DirectoryLayer. They give us *prefix isolation* so we can read/write/scan per model efficiently.

## Large field values

A current cell fits inline when its eight revision bytes and complete encoded
payload total at most 100,000 bytes. This check includes type markers and any
encryption envelope. The first larger value activates FoundationDB layout 3 in
the same native transaction. The schema codec stays at format 2. Small cells
keep their original encoding and reads perform no additional lookup for them.
The [layout rollout guide](../../shared/docs/storage-format-upgrades.md#foundationdb-large-fields-in-the-upcoming-release)
explains how to upgrade a shared directory safely. The first chunked
write in a transaction checks the format marker and upgrade checkpoint
together. Conflicting metadata changes cause a retry or rejection.

A large cell holds a versioned manifest in place of its payload. The manifest
starts with six FF bytes followed by ASCII MK, version 1, big-endian four-byte
payload length and chunk width, an eight-byte revision and a SHA-256 checksum
of the encoded payload. Writers use [98,304-byte pieces](local-testing.md#field-chunk-widths).
The width is stored so future choices do not require rewriting previous values. The last piece may
be shorter. The model-local physical key is

```text
model prefix | 0x0e | fixed record key | qualifier length (4) | qualifier | revision (8) | ordinal (4)
```

With history enabled, the current cell and its matching historical cell share
the same pieces. A replacement keeps earlier revisions and a soft delete
keeps the retained history. Without history, a zero revision identifies the
replaceable current set. A hard delete clears the entire record prefix.
A read fetches only selected or otherwise required values in the same native
transaction. It checks row order, count, lengths, checksum and materialization
budget. A missing or malformed piece fails the read. Logical backups carry the
decoded value, so restore applies the destination's normal storage policy.

This is internal to the adapter. Model validation, key and index size limits,
atomic request and response budgets and native transaction limits still apply.
Use a bounded, independently addressed object for content beyond those limits.
Atomic receipts and migration audit records keep their own encodings.
The [chunk bounds and missing-part proofs](../../../verification/lean/Maryk/Storage/ChunkedStorage.lean)
assume one consistent view and positive widths. The
[runtime tests](../src/commonTest/kotlin/maryk/datastore/foundationdb/FieldChunksTest.kt)
exercise the byte layout, encryption, history, cleanup, corruption and restore.

## Measuring transaction work

Counters are local to an open store and disabled by default.

```kotlin
store.workMetrics.enabled = true
store.execute(request)
val window = store.workMetrics.reset() // read and clear the counters atomically
val latest = window.lastAttempt
```

`snapshot()` leaves the counters intact. `measuredAttempts` counts prepared
ordinary writes, explicit commits and restores, including attempts later
aborted or retried. Replaying a committed receipt adds no write sample.
`estimatedNativeBytes` comes from
[FoundationDB's transaction estimate](https://apple.github.io/foundationdb/api-c.html#c.fdb_transaction_get_approximate_size)
and includes mutations and conflict ranges. `attemptsAboveOneMB` counts
estimates over 1,000,000 bytes. It is advisory. `journalBytes` is the encoded
transaction request length for an explicit commit and otherwise null.
Instrumentation can add a native call and journal sizing. A failed
measurement increments `failedMeasurements` without changing admission.

`chunkWrites` counts sets staged for complete fields and `chunkReads` counts
successfully reconstructed fields. Both include previews and retries. They
report chunk rows, key bytes and encoded payload bytes, excluding manifests,
range clears and native protocol overhead. These counters measure logical
traffic. Use the backend's own metrics for physical disk and network use.
No keys, values or request identifiers are retained.

## Keys and Qualifiers

Maryk uses a “row/column” style: the full FDB key is the subspace prefix + the Maryk key + a “qualifier” representing a property (or property+collection item).

Examples (pseudocode):

| Entry | Encoding |
| --- | --- |
| Latest value for property | `tablePrefix + key + propertyQualifier` → `(version \|\| value)` |
| Object soft‑delete flag | `tablePrefix + key + [0x00]`             → `(version \|\| [0x01])` |
| Creation timestamp | `keysPrefix + key` → `version` (no value payload) |
| Latest version marker | `tablePrefix + key` → `version` (no qualifier; used to derive lastVersion) |

The “qualifier” is generated from Maryk’s property references. Collections (list/set/map) qualify by index or element key. Embedded/object markers use small type markers.

## Value Encoding

- Latest values in `table`: stored as `(version || value)`
  - `version` is Maryk’s HLC timestamp (8 bytes, big‑endian). We use it for concurrency control, “last write wins”, and to expose `firstVersion`/`lastVersion` to clients.

- Historic values in `table_versioned`: stored on a separate key with inverted version bytes in the key suffix:
  - Key: `historicTablePrefix + key + encodeZeroFree(qualifier) + 0x00 + inverted(version)`
  - Value: just `value` (no version prefix, since it is already in the key)
  - Inverting bytes for the version makes newer versions sort before older versions lexicographically, so a forward range scan gives “latest first”.
  - Reserved qualifier `0x08` stores an empty payload for an accepted replicated revision with no field changes.

Historical snapshot reads determine `lastVersion` from the visible qualifier
revisions at the cutoff. A projection, including an empty one, limits the
returned values. FoundationDB may read the record's full retained qualifier
range to determine its revision, including when the last write affected only
an unselected field.

Property deletion uses an empty historic payload. Retained current tombstones
use an exact two-byte `00 00` payload, distinct from the canonical one-byte zero
count of a present empty collection. Incrementing-map tombstones retain allocated
keys; allocation advances only the numeric key bytes, excluding anonymous
collection markers and child qualifiers.

Maryk’s value serialization is reused across storage engines. Simple types are written directly, and for wrappers (e.g. enums, typed values) the inner type bytes are composed accordingly.

Active-case checks and parent replacement follow the
[shared multi-type rules](../../shared/docs/store-behavior.md#multi-type-children).

## Versioning

FoundationDB write transactions always write a new `version` (HLC timestamp) for any changed value(s). For `keepAllVersions = true` we mirror the write into the historic subspace using the inverted `version` in the key. Readers can then:

- Read the latest value from `table`.
- Read to a `toVersion` by scanning the historic subspace only up to the inverted `toVersion` (first match = latest ≤ `toVersion`).

On the historic/versioned tables the version is encoded in the key suffix with inverted bytes, so forward range scans yield latest‑first. Qualifiers are encoded to contain no 0x00 bytes. A single 0x00 separator is inserted between the (encoded) qualifier and the inverted version. This guarantees the separator is the first zero byte and preserves correct lexicographic ordering without extra buffering during scans.

## Soft Delete vs Hard Delete

- Soft delete sets the special “object delete” qualifier on the `table` (and historic if enabled), recording `(version || true)`.
- Hard delete clears:
  - `keysPrefix + key`
  - All `tablePrefix + key + ...`
  - All `table_versioned + key + ...` (if present)
  - And prunes related unique/index entries.

Ordinary reads hide soft-deleted objects. Pass `filterSoftDeleted = false` to
include them. A hard delete removes the record's values and retained field
history. A deletion marker can remain for replication or update-history
queries. It cannot reconstruct the erased values.

## Uniques

Uniques are stored in `unique` as:

- Key:   `uniquePrefix + (uniqueRef || valueBytes)`
- Value: `(version || keyBytes)`

On insertion, we first read to check if a value already exists, and fail if the unique is taken. On update/delete we remove the unique entry (and, if historic is enabled, write a historic “tombstone” or snapshot into `unique_versioned`).

Mutation cleanup reads the stored unique-property descriptors in its own native
transaction. This includes dynamic map/list/typed references introduced by other
open writers, so hard deletion purges their retained ownership history while
preserving claims belonging to other records.

## Indexes

Indexes are stored in `index` as:

- Key:   `indexPrefix + indexRef + (indexValueBytes || keyBytes)`
- Value (latest): `version`
- Historic: `index_versioned + encodeZeroFree(indexRef || (indexValueBytes || keyBytes)) + 0x00 + inverted(version)` → entries record index changes. An empty value activates the entry and a single byte `1` removes it. Historic scans skip malformed markers when choosing the newest eligible state and map visible entries back to records at `toVersion`.

This design enables:

- Efficient scans in index order with or without a starting key.
- Partial prefix scans (e.g. “all rows for this severity”).
- Historic scans (if enabled) to see which keys matched an index at a given time. Historic index scanning is supported and used when `toVersion` is provided.

## Get, Scan, and Changes

| Read operation | Behavior |
| --- | --- |
| Get by key | Check the record's creation version in `keys` and apply the filters. Read current values from `table`, or use `table_versioned` for a `toVersion` cutoff. |
| Scan by key | Walk the eligible key ranges in the requested direction and collect up to `limit` matching records. |
| Scan by index | Read matching entries in `index` and follow each record key. With `toVersion`, use `index_versioned` to resolve membership and ordering at that revision. |
| Scan updates | Select the records in query order. The [default current window](#update-history) can select recently changed records first. Synchronization events are chronological. |
| Get or scan changes | Return [field changes grouped by record and revision](../../../core/docs/query/history.md#getscan-changes). The default `maxVersions` is one. |

## Filtering

Maryk’s filter DSL (Exists, Equals, Range, Regex, etc.) is evaluated by matching qualifiers to property references:

- For exact property references we do a direct get on `table` or scan `table_versioned` up to `toVersion`.
- For “fuzzy” references (like any element in a list/map) we scan the qualifier space under the property prefix.

Soft delete filtering is layered in: if `filterSoftDeleted` is true, we check the soft delete indicator and hide those rows.

## Error Handling & Validations

Outside an explicit atomic request or transaction scope, each add, change, or delete object is committed in its own FDB transaction. Read-for-write validation (uniques and parent existence for nested values) runs inside that object's transaction to avoid races. FDB retries conflicting transactions, and Maryk returns validation errors (for example, a unique violation) as structured per-object statuses. A multi-object request is therefore not atomic: objects committed before a later failure remain committed.

Explicit `AtomicRequest` execution uses one transaction across every participating
model instead. Conditions and schema fences are read inside that transaction;
values, indexes, history, cluster-log entries, and the successful retry receipt
commit together. Transaction retries discard attempt-local notifications. See
[Atomic requests](../../../core/docs/query.md#atomic) for the bounded contract.

Interactive transaction scopes use the same commit boundary for an ordered
read/write journal. A revision fence protects point reads and range decisions,
while durable responses receive ordered mutation versions at commit. Preview
never publishes its staged bytes. See
[Serializable transactions](../../../core/docs/query.md#serializable-transactions).

## Why use separate historic subspaces?

Keeping current data in `table` and history in `table_versioned` gives us:

- small and fast lookups for “latest” queries;
- predictable scans for “as of” queries without mixing current and historic writes;
- forward‑only streaming (because of inverted version suffix) for time windows.

This maps neatly to FoundationDB’s range read strengths, while preserving Maryk’s model semantics.

## Update History

When `keepUpdateHistoryIndex = true`, each add/change/delete also writes:

- Key: `updateHistoryPrefix + inverted(version) + key`
- Value: empty for an ordinary event or one byte `1` for a hard delete.

Two requests use this index for different purposes.

- [`scanUpdateHistory`](../../../core/docs/query/history.md#getscan-update-history)
  pages through retained revisions, newest first. It requires both
  `keepAllVersions` and a ready update-history index.
- [`scanUpdates`](../../../core/docs/query/updates.md#newest-first-subscription-ordering)
  can use a ready index to select the most recently changed records for its
  default current window. An explicit order, start key or version bound changes
  this behavior. The order of the selected records is separate from the
  chronological order of the synchronization events.

A malformed marker cannot assert a hard delete. History reads reconstruct
ordinary events from primary history. The newest-first object scan accepts a
damaged marker only when the primary record's latest revision matches it.

## Opening storage format 2

Read the [storage upgrade guide](../../shared/docs/storage-format-upgrades.md)
for rollout, conversion and recovery requirements. The details below describe this
engine's persisted layout.

Opening conversion rewrites source definitions and dependencies with their
current codec markers. Once the store format is published, persisted schemas
must carry those markers.

Schema publication records a generation with the root definition, dependencies,
and codec marker in one transaction. Startup can reuse preloaded bytes when
the stored generation still matches. A missing or changed generation makes
startup reread the stored schema. Schema publishers that share a store must all
update the generation.

Opening maintenance flags and history backfills follow the
[shared opening contract](../../shared/docs/storage-format-upgrades.md#opening-maintenance).

FoundationDB stores its durable mutation clock in 64 shared buckets at
`__updates__/v1/hlc_max` under the store root. A committed record mutation
atomically advances one bucket whether or not the cluster update log is
enabled. Opening reads the bucket maximum to seed the local clock, including
versions written by models omitted from the current configuration.

A committed transaction also records its receipt version for each targeted
mutation key. Subsequent ordinary writes to any of those keys choose a higher
version inside their native transaction, including through an already-open
connection. This per-key ordering guarantee does not make the receipt a
cluster-wide snapshot.

To upgrade an existing Maryk 0.14.0 store, stop all old Maryk processes before
opening it with the new runtime. Opening takes the maximum of the legacy
journal buckets and the per-model watermarks, including models omitted from
the current configuration. It saves that maximum with the new layout marker
and then removes legacy watermark metadata. Reopening resumes any unfinished
cleanup. The clock upgrade leaves records and indexes in place. Finish any
incomplete legacy clock recovery or storage-format upgrade with the original
runtime before switching. After the clock upgrade, run only writers that use
the new layout.

FoundationDB cluster logs distinguish released and current transport payloads
in an existing type bit, including packed floating value objects and NANOS
DateTime collections. Released packed DateTime pairs are decoded using the
recorded format, preserving every element even when their bytes also resemble
one current framed value. Old queued payloads can be read without a queue rewrite
or extra log-envelope bytes.

FoundationDB stores the released receipt tag in its manifest and reconstructs
the tagged logical receipt from unchanged 80,000-byte chunks. Converted manifests retain their format tag. Receipt limits include the fingerprint and
current envelope.

## Unique ownership and replication

See [store behavior](../../shared/docs/store-behavior.md) for deletion, final unique
ownership, replication ordering and deleted-inclusive scans.

Removing an optional encrypted value decrypts its previous value for validation before clearing the stored cell.
