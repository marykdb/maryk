# IndexedDB Storage Layout

One IndexedDB database is opened per Maryk database name.

Object stores are created per model and storage family.

## Global Stores

| Store | Purpose |
| --- | --- |
| `meta` | Storage version, history options, model signatures, encoded model definitions, and migration metadata. |

## Current State Stores

| Store | Key | Value |
| --- | --- | --- |
| `k:modelId` | record key | current metadata and current value snapshot |
| `t:modelId` | key scope + qualifier | encoded current value |
| `i:modelId` | index ref + encoded index value + record key | record key marker |
| `u:modelId` | unique ref + encoded unique value | record key |

Current point reads prefer the key snapshot and table rows. Current table scans cursor over `k:modelId`. Current index scans cursor over `i:modelId`. Unique lookup uses direct `get` on `u:modelId`.

Fixed-width historic index and deletion markers use bulk reads when the
requested row count times the encoded width fits the page budget. History
backup checks update-history keys in bulk and reads the marker for a missing
snapshot to distinguish a hard deletion from lost history.

Variable-width batched scans on JS and Wasm stop the native cursor after the row
that brings the page to 1 MiB of encoded keys and values, or at the requested
row count. The next page resumes strictly past that key in scan order. A
single larger row is still delivered whole. This budget covers read-ahead,
excluding browser object overhead and results retained by the caller.

Current index scans prepare up to eight snapshots per window. They count
the encoded record keys and snapshot bodies before requesting the next
snapshot. Descending change-log reads count the log keys, payloads and
matching update-history copies together. The native reader finishes the
evidence for the crossing revision in the same transaction. Both paths
resume after the processed prefix, including when a single row exceeds 1 MiB.

Browsers with `getAllRecords` can reuse a measured directory page count.
A reader remembers up to 64 sets of bounds, directions and limits. For a
directory populated locally from empty, the writer can also track minimum
and maximum encoded row sizes. It verifies emptiness or the preceding
revision inside each native write transaction and publishes the size bounds
only after commit. This adds one probe to eligible writes.

The browser runtime remembers the last verified width bounds for one
directory per database across connection close and reopen. It keeps at
most 64 databases, with names up to 256 characters and directory names up
to 64 characters. This cache holds names, revisions and sizes. Record keys,
values and measured page windows stay out of it. Reloading the page clears
the cache. No additional IndexedDB writes are needed.

The reader checks the Maryk transaction revision and fetches the records
in the same readonly transaction. Bulk reads still check the byte budget.
An unknown revision or inconclusive size bounds require a cursor measurement.
For unprojected plaintext snapshots without reserved fields, the decoder
validates the framing before reading values directly from the snapshot.
Snapshots with more than 256 cells use the existing row decoder.

## History Stores

Created when `keepAllVersions` is enabled.

| Store | Key | Value |
| --- | --- | --- |
| `c:modelId` | key scope + version | versioned change payload |
| `ht:modelId` | key scope + inverted version | metadata and value rows snapshot |
| `hi:modelId` | index ref + encoded index value + record key + inverted version | active/tombstone marker |
| `hu:modelId` | unique ref + encoded unique value + inverted version | record key or tombstone |
| `hik:modelId` | key scope + historic index row key | historic index row key |
| `huk:modelId` | key scope + historic unique row key | historic unique row key |

`ht:modelId` lets historic point, table and referenced-property reads resolve the latest snapshot at or before `toVersion`.
An accepted replicated revision with no field changes stores a snapshot with the
same values and newer metadata, along with an empty change list in `c:modelId`.
When emitting a creation through `getUpdates` or `scanUpdates`, the store returns
the values and deletion state at creation. It uses the retained snapshot at that
revision or reconstructs the creation from its change log.
Snapshot identities must contain the exact length-prefixed record scope followed
by eight version bytes. Readers skip malformed identities before selecting the
latest snapshot, including across native cursor batches. They leave those rows
untouched. A selected canonical snapshot must have `lastVersion` equal to its
stored row version and `firstVersion <= lastVersion`. Mismatched metadata raises
`StorageException` instead of leaking another revision's values or metadata;
readers do not reconstruct unknown data.

Change-log readers apply inclusive version bounds to the stored row identity
before decrypting or decoding its payload. Readers and index rebuilds check the
model's key width and the exact revision suffix before using a versioned row. Excluded payloads cannot make a bounded
query fail. Included `c:modelId` and `uh:modelId` payloads must contain exactly one
revision matching the row's record key and version. A mismatch raises
`StorageException`; readers neither rewrite the row nor attach its changes to a
different record or version. Cross-context change-journal replay applies the same
payload identity check.
When the optional update-history index lacks a copy of a logged change and its
exact retained snapshot exists, change and update reads compare the change
against that snapshot.

With retained history, point and scan change reads can reconstruct a missing
creation entry from the exact creation snapshot. A missing change at the visible
record's latest revision fails the read when that revision is in the query window.

`hi:modelId` lets historic index scans use IndexedDB ranges over Maryk index values. The reader collapses the latest visible row per indexed row so historic tombstones are handled correctly.

Fixed-width ascending scans can emit the first visible marker immediately.
Other scans group keys by their guaranteed common width and keep up to 256
distinct base keys at once, including deletions. A longer key can share a
prefix with a shorter key whose timestamp changes their physical order.
If a group exceeds the window, the reader revisits that group only when
the caller still needs more results.

Before counting an index candidate toward the result limit, indexed value,
change, and update scans verify that it matches the record at the requested
revision. A historic index marker must be a single byte, either zero or one.
Readers skip malformed markers before resolving the latest visible row.
When secondary index coverage is missing, opening the store rebuilds
current entries from current records and reconstructs historic entries and
cleanup keys from retained snapshots. A coverage marker records completion of
the rebuild. Use [secondary index verification and repair](../../shared/docs/migrations.md#secondary-index-verification-and-repair)
to check the entries when that marker is already valid.

`hu:modelId` lets historic unique scans resolve the latest visible key for a unique value at or before `toVersion`.

`hik:modelId` and `huk:modelId` are cleanup sidecars. They let hard delete purge only historic secondary rows owned by the deleted object, instead of scanning whole historic secondary stores.
Cleanup derives the target from the scoped key. For a secondary index it checks
the record key embedded in that target. For a unique-value release it checks
which record held the preceding claim. An ambiguous release stays in history.
Index retirement and targeted rebuilds also identify cleanup targets from
their scoped keys, so a damaged sidecar value cannot remove another index's
cleanup entry.
Secondary index verification checks that each historic index row with a valid
marker has its cleanup key. Repair reconstructs those keys from retained snapshots.

## Update History Store

Created when `keepUpdateHistoryIndex` is enabled.

| Store | Key | Value |
| --- | --- | --- |
| `uh:modelId` | inverted version + record key | versioned change payload or hard-delete marker |

`scanUpdateHistory` uses this store for newest-first history scans and
requires both `keepAllVersions` and `keepUpdateHistoryIndex`.
Each creation or change uses the snapshot at that exact revision for filtering
and projection. If the snapshot is missing, the query reports a storage error.
A change-log entry at the same key and revision also prevents a contradictory
hard-delete marker from emitting a removal.

History row keys must contain exactly eight version bytes followed by the model's
fixed-size record key. Paging and the hard-delete/sensitive-history startup
migrations validate this identity before decoding or deriving other rows.
Legacy deletion backfill and change-log encryption use the stored model's key
width and sensitive-field definitions, so a rejected application schema change
leaves history readable with its original schema.
Malformed short or long identities are skipped without consuming a page entry,
creating deletion metadata, or rewriting the malformed source row.

Hard-delete scans skip malformed entries in `hdk:modelId` before applying the
result limit. When a filtered scan reconciles a client's ordered keys, it checks
whether each missing key existed at the requested revision. If the key was
deleted and reused, the old deletion applies only until the replacement was
created. A replication deletion marker in `hd:modelId` must contain exactly
eight version bytes. Replication and compaction report a storage error if they
cannot establish its version.

## Key Scoping

Rows that belong to one object use a length-prefixed object-key scope before the row suffix. This prevents prefix collisions where one raw Maryk key starts with the bytes of another key.

## Sensitive Values

Sensitive current and historic table values are encrypted before being written. Sensitive unique values use deterministic lookup tokens when the provider supports `SensitiveIndexTokenProvider`.

Sensitive indexed properties are rejected. Use an explicit blind-index field instead.

## Incrementing-map lifetime metadata and opening recovery

Allocation maxima live in `meta` below `maryk.incmap/<modelId>/`, followed by the
length-prefixed record key and canonical incrementing-map qualifier. The value is
the key definition's ordinary encoded maximum. Replacements and removed ancestors
retain this lifetime maximum; hard deletion clears it. A separate
`maryk.incmap.verified/<modelId>/` record attests complete recovery of a released
record's allocations and is also cleared on hard deletion.

The released unversioned layout upgrades directly to storage format 2. It physically removed deleted table rows and rebuilt
complete snapshots, so retained collection count `[0]` proves a present empty
collection. Those ordinary bytes are preserved. All collection-bearing schemas
are inventoried even when they have no floating-point properties.

Released incrementing-map maxima already erased by replacements or removals
cannot be inferred from current values. Creation-only records require no history.
Edited records require retained complete snapshots or an externally verified
recovery of every allocation maximum, including removed map instances. Historic
qualifiers seed watermarks before source rows move; interrupted retries never
lower them. Creation and latest snapshot frontiers validate the retained bounds,
but cannot prove that no intermediate snapshots were erased. History must have
been enabled continuously and never pruned. Otherwise recover from an authoritative
application log or backup. Opening fails with the model and record identity if
the evidence is insufficient; writing a recovery attestation alone is not a repair.
Application migrations must remap lifetime metadata when changing record keys,
incrementing-map qualifiers or their key definitions.

## Cross-context commit journal

Commit journal keys contain eight committed-clock bytes and four sequence bytes.
The encoded event version must be at or below that clock; imported historical
events may retain an older event version. An addition's snapshot must carry
that event version as both its creation and latest revision. Replay reports a
`StorageException` for revision mismatches or malformed framing, including
truncated keys and extra bytes in changes or deletions. Active listeners must
resubscribe for a fresh snapshot. Replay preserves the stored journal entry.

### Ordered checks

Checks compare complete values at their position in the materialized change list.
Earlier changes are applied to a private value view before evaluating the next
Check; a failed Check publishes no rows. Incrementing-map additions are materialized
before this evaluation, and missing parent maps are seeded only for preceding value
writes. Requests without Checks retain the direct materialization path.

## Current values and allocation

Soft deletion preserves the current snapshot payload even when history is
disabled. Older deleted snapshots which omitted that payload fall back to their
retained table cells for reads and filters; an empty cached snapshot does not
erase the retained values.
Self-contained journal entries preserve valid empty deleted records, and
`getUpdates` retains deletion-at-creation even without historic snapshots.
Mutation no-op detection compares ordinary encoded cells before encryption, so
distinct Float32/Float64 NaN payloads retain their unique identities through
changes as well as initial writes. The codecs keep distinct raw patterns they
receive, and encoded cells and unique keys retain those bytes across reopen.

The JavaScript target cannot guarantee arbitrary NaN payload identity through its
`Number` values. In Chrome/V8, assigning a NaN to a numeric object field or array
element can canonicalize its payload before Maryk constructs `Values` or a query
filter. This input limitation does not indicate conversion of existing encoded
cells. Use the Wasm target when storage and query round trips must retain supplied
Float32/Float64 NaN payloads. Floating-point arithmetic may itself change NaN
payloads, and a codec cannot recover bits already canonicalized by its caller.
Finite values and signed zero retain the normal query and uniqueness contract.

Incrementing-map allocation retains a per-record watermark in metadata. Removing
the greatest entry or replacing the map does not reuse allocated keys after
reopen. Watermarks commit with the mutation and are cleared by hard deletion.
Allocation follows preceding value writes in the request and rejects numeric
overflow before changing the record.

## Opening storage format 2

Read the [storage upgrade guide](../../shared/docs/storage-format-upgrades.md)
for rollout, conversion and recovery requirements. The details below describe this
engine's persisted layout.

The converter rewrites records, retained snapshots, index descriptors and
change logs. It publishes the store format marker after verified conversion
and rewrites the per-model schema codec markers with their definitions. Tagged transaction receipts
retain their replay semantics.
