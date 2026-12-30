# Adopt records gradually

Updating a dependency and changing a storage schema are separate decisions.
Start by keeping the existing model objects, module ids, keys, field numbers,
index order and registered stores. Refresh locks or verification metadata from
the artifacts you have chosen. Keep the same Maryk version across modules.

## Choose a boundary

| Goal | Add | Keep |
| --- | --- | --- |
| Continue using existing models | No record tooling | Native values, graphs, requests and validators |
| Construct a Kotlin object | `ObjectDataModel` and `values.construct(...)` in Core | Your constructor and property types |
| Return less data | [Typed selections](../../core/docs/typed-queries.md) in Core | The full editor's write contract |
| Reuse an existing transport type | A mapped model with typed getters | Existing wire names, default policy and custom storage adapters |
| Add a service or offline client | [Only the required modules](../../service/README.md) | Authorization and retention decisions in the application |

For applications using the experimental records module, replace
`maryk-records` with `maryk-serialization`. Declare a mapped `ObjectDataModel`
per storage representation. Link nested models with `include(ChildModel)`.
Use `MessageModel.mapping` for storage and `DeviceCodec(MessageModel)` in
`:sync`. Classic Core applications need no new dependency.

The serializer-aware `Ref(path, serializer, read)` factory remains in
`:serialization`. Import `maryk.refs.serializer` to read serializer metadata.
For a custom subclass, use the Core constructor `Ref(path, read)` and
keep the codec in your adapter.

## Catch mistakes while building

Call [Core schema checks](../../core/docs/datamodel.md#check-a-schema-before-opening-a-store)
in a common test. Keep an independent baseline with the last shipped model
IDs and definitions. Compare the actual registered roots and exercise orders
that rely on indexes. Include each configured storage representation in
[mapping tests](../README.md#validate-a-mapping).

These checks inspect evaluated Kotlin models. Tests must construct the
models and orders that matter. They do not scan unexecuted source files.

## Check storage and rollback

1. Back up the data and confirm the restore path. Compare the encoded root
   definitions and their dependencies. Pay special attention to map keys, enum
   numbers, multi-type cases, presence markers, native references and time precision.
2. Read a complete row, a projection with a missing optional field, a historical
   row and a soft-deleted key. Check any partial update against an untouched
   sibling. Compare scan order, page boundaries and cursors.
3. Exercise an idempotent committed transaction across a reopen. Use the same
   request id and payload. The committed revision must stay the same. A changed
   request must never receive the first response as a successful replay.
4. Force a stale write. Existing validation errors remain available. New code
   can check `validationFail.versionMismatch` instead of parsing a message.
   Reload the authorized record and let the application resolve the conflict.
5. Where rollback matters, reopen a disposable copy with the old reader after
   a new write. Check the records and the transaction receipts independently.

Stores automatically compact eligible transaction receipts. Existing full receipts remain readable. Upgrade all readers before writing. Older readers may reject compact receipts. See [transactions](../../core/docs/query/transactions.md).

A readable receipt does not establish compatibility of every database layout.
Review [storage upgrades](../../store/shared/docs/storage-format-upgrades.md),
especially the FoundationDB clock layout and large fields. Do not mix coordinated
and uncoordinated history writers. Never point a migration experiment at the
only copy of a store.
