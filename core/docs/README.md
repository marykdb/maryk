# Data modeling

Start with the record your application reads and edits. A Maryk model gives
that record named fields, validation rules and stable field numbers. You can
[create and validate values](datamodel.md#define-a-person) with Core alone.
Add a store when you need to save, query or version the record.

## Design a record

1. Decide [what belongs together](data-design.md). Embed data that shares a
   lifecycle. Give independently edited records their own keys.
2. Choose a [model type](datamodel.md) and define its
   [properties](properties/README.md). Each field number is local to one model.
3. Pick a [key](key.md) for identity and the most common scan order. Add
   [secondary indexes](index-design.md) for other access patterns.
4. Decide how to [serialize values](serialization/README.md) for files and
   APIs. A client reading ProtoBuf needs the same field numbers as the writer.

## Work with stored data

| Task | Start with |
| --- | --- |
| Save, edit, delete or page through records | [Reading and writing](query/reads-writes.md) and [property operations](properties/operations.md) |
| Return a subset of fields | [Property references](properties/references.md) and [reference graphs](reference-graphs.md) |
| Find and summarize records | [Filters](filters.md) and [aggregations](aggregations.md) |
| Use a response in another request | [Collect and inject](collectAndInject.md) |
| Coordinate writes across records | [Atomic requests and transactions](query.md#choosing-a-write-boundary) |
| Show a record at an earlier time | [Versioning](versioning.md) and [history](query/history.md) |
| Keep a client up to date | [Synchronization and live views](query/updates.md) |

See the [query overview](query.md) for the full set of request types or
[compare stores](../../store/README.md) to choose an engine.
