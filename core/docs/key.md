# Keys in DataObjects

Every DataObject is stored under a unique key that acts as its identifier. Adding data with an occupied key returns `AlreadyExists`; it does not replace the stored record. Use a change request to update it, or explicitly undelete a soft-deleted record.

## Default UUID Keys

If no key definition is provided the model generates 128‑bit UUIDv4 keys. They are random and spread writes better in distributed stores.

## UUIDv4 vs UUIDv7

| Key type | Ordering | Write distribution |
| --- | --- | --- |
| UUIDv4 | Random; no natural time order for scans | Better write spread and lower hotspot risk in distributed mode |
| UUIDv7 | Time-ordered prefix; better temporal scan locality | Can hotspot on write-heavy distributed shards because many new keys land near each other |

Choose UUIDv4 for high write concurrency on distributed backends. Choose UUIDv7 when time-order scans are primary and hotspotting is acceptable.

## Choosing the Right Key from the Start

Design the key carefully: once data is stored its structure cannot change without heavy migrations. Optimise the key for the primary access pattern. Secondary use cases can often be handled later with an index.

## Properties for Key Structure

Key structures must have fixed byte lengths so they can be indexed and scanned efficiently.

Properties used in a key must be required and final. Use an immutable creation
time for time-based keys; an editable timestamp belongs in a secondary index.
Changing a key property cannot move an existing record to another key.
For schemas that declared a reference key property editable, ordinary changes
and update replay must still preserve the stored reference. An earlier write
that left the stored key and record values inconsistent needs an explicit
data migration.
When an add or replay supplies an explicit key, its property-derived parts must
match the values in the record. Generated UUID parts can retain their supplied
bytes.

Key parts must have predictable sizes. Numbers, dates, fixed bytes, references, enums, booleans, multi‑type type IDs and small value objects all qualify. Strings, flexible bytes, collections and embedded models cannot be used because their length varies.

## Looking up a record by key

If the key comes entirely from properties, use `Model.key(values)` with a
complete record or [`Model.keyFrom`](query/reads-writes.md#looking-up-a-composite-key)
with just the source references and their values. For a reversed timestamp,
supply the original timestamp. If any part is a generated UUID, keep the
key returned by Add.

## The Order of Keys

Keys are stored in order. If the key begins with a reference, scans can jump directly to that reference.

If data is often requested newest‑first, store a reversed timestamp in the key so scans return recent results first.

## Tips on Designing a Key

- **Consider performance:** The key structure should be optimized for the most common use cases, as this will directly
  impact the performance of data retrieval and scans.
- **Entity association:** If data "belongs" to a particular entity or person, start the key with a reference to that
  entity or person. This associativity can streamline searches.
- **Time ordering:** If data needs to be ordered by time, include the time in the key. If newer data is frequently
  requested first, reverse the time to prioritize its retrieval.
- **Type identification:** If the data has a primary multi-type property, include the type ID in the key to enable quick
  retrieval of data objects of a specific type. Ensure that any time information follows the type ID to maintain
  chronological order.
- **Date precision:** If timestamp precision is insufficient for your application's needs, consider appending
  a random number to the key for additional uniqueness.
- **Use indexing:** If you find that your key structure is not optimized for your primary use case, utilize indexing to
  improve performance. This is especially beneficial when dealing with large datasets.
