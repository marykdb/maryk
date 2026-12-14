# RocksDB Record Storage Structure

Maryk groups model metadata, keys, values and indexes into RocksDB column
families. The history settings determine which additional families store
older values and version-ordered updates.

## Store metadata column family

Besides the per‑model column families, Maryk keeps a single metadata column family shared by the entire RocksDB store. Its byte is `0`. It contains the mapping from *model id → model name*, persisted as:

- **Key:** one byte prefix `0x01` (defined as `MODEL_NAME_METADATA_PREFIX`) followed by the model id encoded as a fixed 4‑byte big‑endian `UInt`.
- **Value:** UTF‑8 encoded model name.

This metadata is written whenever a model definition is stored and read during startup to verify that the configured `dataModelsById` still matches the persisted schema. Because the keys are namespaced with the prefix byte, the same column family can later host new metadata types without risking collisions.

## Column Family Layout

Each DataModel is represented by multiple column families that hold the actual data. At minimum a model has `Model`, `Keys`, `Table`, `Index` and `Unique`. When `keepAllVersions = true` the historic variants are also created to store previous versions. When `keepUpdateHistoryIndex = true` an extra `UpdateHistory` family is created for version-ordered update scans.

The column family name is a compact byte array made of two parts: a single type byte followed by the varint‑encoded model id. The type byte values are:

| Column family | Type byte | Created when |
| --- | --- | --- |
| Model | 1 | Always |
| Keys | 2 | Always |
| Table | 3 | Always |
| Index | 4 | Always |
| Unique | 5 | Always |
| Historic Table | 6 | `keepAllVersions = true` |
| Historic Index | 7 | `keepAllVersions = true` |
| Historical Unique (retired) | 8 | Legacy stores only |
| Update History | 9 | `keepUpdateHistoryIndex = true` |
| Replication Tombstone | 10 | Always |
| Historical Unique | 11 | `keepAllVersions = true` |

The model id is the `UInt` key from `dataModelsById` passed to `RocksDBDataStore.open`.

For efficient scans, the `Table` and `HistoricTable` families use a fixed‑length prefix extractor sized to the model key. The historical table and secondary index use a custom comparator so qualifiers sort before versions (see `VersionedComparator`).

Historical secondary index values use an empty marker for an active entry,
one byte `0` for a removal, and one byte `1` for a soft-deletion marker.
Readers skip malformed markers before choosing the visible state at the
requested revision.

## Model
Stores the persisted model definition for the data.
Used to validate compatibility between stored data and client model definitions or to retrieve the structure for inspection apps.

## Keys
Contains all object keys and their creation versions. Scan operations iterate this family to enumerate keys in order.

## Record Structure
Each record is represented by multiple key/value pairs across the families. The exact encoding differs per family and whether history is enabled.

## Table (latest values)
A record is stored with the following structure within the `Table` family.

| Key → value | Meaning |
| --- | --- |
| `KEY` → `VERSION` | Creation version. Written once, never changed. |
| `KEY \|\| SOFT_DELETE_INDICATOR(0x00)` → `VERSION \|\| Boolean` | Object‑level soft delete flag. |
| `KEY \|\| LAST_VERSION_INDICATOR(0b1000)` → `VERSION` | Last write version; updated on any add/change/delete. |
| `KEY \|\| QUALIFIER` → `VERSION \|\| VALUE` | Property values. The qualifier encodes the property reference (and collection item, where applicable). |

Current property tombstones use an exact two-byte `00 00` payload. This is
distinct from the canonical one-byte zero count of a present empty collection.
Incrementing-map tombstones retain allocated keys; allocation ignores anonymous
collection markers and child qualifiers when advancing the numeric key.

Active-case checks and parent replacement follow the
[shared multi-type rules](../../shared/docs/store-behavior.md#multi-type-children).
  
## Index (latest)
`INDEX_REF || VALUE_BYTES || KEY` → `VERSION`

Indexes allow range scans over value prefixes and disambiguate duplicates by appending the primary key.
  
## Unique (latest)
`UNIQUE_REF || VALUE_BYTES` → `VERSION || KEY`

Unique entries map a unique value (or composite) to exactly one record key.
  
## Historic Table (all versions)
Stores all versions of values by appending the inverted version to the qualifier. Newest versions sort first.

- `KEY` → `VERSION` – Creation version (also stored in historic).
- `KEY || SOFT_DELETE_INDICATOR || inverted(VERSION)` → one-byte deletion flag.
- `KEY || 0x08 || inverted(VERSION)` → empty value (accepted replication revision with no field changes).
- `KEY || QUALIFIER || inverted(VERSION)` → `VALUE`.

## Historic Index
Supports “as of” queries on indexes.

- `INDEX_REF || VALUE_BYTES || KEY || inverted(VERSION)` → empty (set) or `[0x00]` (unset) marker.
  When an index value changes, the previous value is recorded as an `unset` at the same version.

## Historical Unique

Historical unique ownership uses bytewise column family 11. Each key contains
two separately framed components, the property reference and value or token,
followed by the complemented eight-byte big-endian revision. Inside a
component, `00 FF` encodes zero and `00 00` ends the component. A claim stores
`01 | record key`. A release stores `00`.

On first history-enabled open of a legacy model, RocksDB rebuilds the column
family from retained primary history under its exclusive database lock. It
validates ownership transitions and compares the rebuilt final snapshot with the
current primary record. Older releases could advance the latest revision for a
replicated no-op without writing a history cell. Startup publishes the new metadata envelope and durable
completion marker after verification, then drops the retired family. Interrupted
builds restart from primary history. Use compatible source schemas and any keys needed to
read sensitive records. Keep the original engine backup for rollback because
the metadata version prevents older runtimes from opening the migrated store.

## Update History
Supports model-wide update scans ordered by latest change.

- `inverted(VERSION) || KEY` → empty for an ordinary event or one byte `1` for a hard delete.

With `keepAllVersions` and a ready update-history index,
[`scanUpdateHistory`](../../../core/docs/query/history.md#getscan-update-history)
uses this family to page through retained revisions, newest first.

[`scanUpdates`](../../../core/docs/query/updates.md#newest-first-subscription-ordering)
can use the same index to select recently changed records for the default
current window. Omitting `order` alone is insufficient. A start key or version
bound also changes which scan runs. Synchronization events remain chronological.

A malformed marker cannot assert a hard delete. History reads reconstruct
ordinary events from primary history. The newest-first object scan accepts a
damaged marker only when the primary record's latest revision matches it.

## Opening storage format 2

Read the [storage upgrade guide](../../shared/docs/storage-format-upgrades.md)
for rollout, conversion and recovery requirements. The details below describe this
engine's persisted layout.

Opening maintenance flags and clock/history backfills follow the
[shared opening contract](../../shared/docs/storage-format-upgrades.md#opening-maintenance).

The transaction revision nonce now uses a separate metadata key from receipt
IDs. The formerly colliding transaction ID `revision` remains valid. Opening conversion moves an exact 16-byte legacy nonce and preserves receipts at
that key. A current-format store with an unconverted nonce requires recovery.
## Unique ownership and replication

See [store behavior](../../shared/docs/store-behavior.md) for deletion, final unique
ownership, replication ordering and deleted-inclusive scans.

History exports decrypt sensitive cells with their model, record and property
context, including after reopening. Portable restore can encrypt those values
with the target store's provider. Stored collection changes export complete
selected collection values at each affected version so list resizing and newly
created nested containers replay without losing unchanged members.
