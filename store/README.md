# Maryk Stores

Define your models once and use the same typed requests across Maryk stores.
Choose an engine for where the data lives, then check its support for the
history, transactions and recovery your application needs.

## Selecting an Engine

| Store | Choose it when | Plan for |
| --- | --- | --- |
| [Memory](memory/README.md) | You need a disposable store for a test, demo or cache on any Maryk target. | Records disappear on close. |
| [IndexedDB](indexeddb/README.md) | A JS or WasmJS browser app needs local persistence. | Browser storage limits and coordination across tabs. |
| [RocksDB](rocksdb/README.md) | A desktop, mobile or server process owns an embedded database. | One process holds the directory lock. Close it before opening the same path in another tool. |
| [FoundationDB](foundationdb/README.md) | Several processes need distributed transactional storage. | Run a cluster and install the matching client library (`libfdb_c`). |
| [Remote](remote/README.md) | A client needs to reach a running Maryk server. | The server owns the storage. The available operations depend on both peers and the backing store. |

FoundationDB and Remote target the JVM, Linux x64 and ARM64, and macOS ARM64.
See [platform support](../README.md#platform-support) for the full target list.

## Choose a history policy

- To read a record as it was at a version, enable `keepAllVersions` and pass
  `toVersion` to a read. Use `getChanges` for the revisions of a specific record.
- For newest-first pages of revisions, also enable `keepUpdateHistoryIndex`
  and wait for the index to be ready. Use [update history](../core/docs/query.md#getscan-update-history)
  with its continuation cursor.
- To synchronize a client, apply [updates](../core/docs/query/updates.md) in
  chronological order. A scan cursor continues a query. Pin a version separately
  if you need a consistent historical view across pages.

For recovery or transfer to a different engine, start with [Backup and restore](shared/docs/backup-restore.md).
For measured request costs and projection tradeoffs, see [datastore performance](PERFORMANCE.md).

## Choose a write boundary

Inspect the status of each item after an ordinary add, change or delete. A batch
of requests runs in order and can leave earlier writes committed if a later
request fails. Use an atomic request when all changes are known up front.
For decisions based on reads and staged changes, use a
[serializable transaction](../core/docs/query.md#serializable-transactions)
on a supporting store.

For a flow of independently replayable writes, use
[`writeStream`](../core/docs/query/transactions.md#streaming-writes). It
commits bounded groups in order and reports the confirmed prefix. Keep writes
that must succeed together in one explicit transaction.

## If a write loses its reply

A connection can break after the store commits. Repeating an add with a new
generated key can then create a second record. Keep the original request or
transaction handle until you know the outcome.

| What you submitted | How to continue |
| --- | --- |
| Ordinary add, change or delete | Read the affected records and reconcile their keys and versions with the intended change. Check each member of a batch separately. |
| [Atomic request](../core/docs/query/atomic.md#retries-and-uncertain-outcomes) | Retry the identical request with its original `changeSetId` against the same store. An existing receipt returns the committed result. |
| [Transaction](../core/docs/query/transactions.md#retries-and-commit-recovery) | Call `resolveCommit()` on the original handle from an active coroutine. Wait for confirmation before triggering external effects. |

Also decide what must survive a machine failure. RocksDB defaults to an
asynchronous write-ahead log. If a successful commit must wait for a log sync,
choose [synchronous writes](rocksdb/documentation/configuration.md#write-acknowledgements)
when opening the store. A sync adds latency. Measure it with the batch sizes
you expect to use.

## Atomic changes across models

`executeAtomic(AtomicRequest)` is an explicit, optional capability for bounded
changes across root models in one store. It protects validation and concurrency
guards and commits the complete change-set or none of its member mutations.
Existing requests retain their current semantics. Inspect `supportsAtomicRequests`
before offering this operation. Unsupported stores return an explicit response.
`atomicCapabilities` reports fixed operation and backend resource ceilings. Limit
rejections expose machine-readable details through `AtomicResponse.failure`.

| Engine | Atomic boundary |
| --- | --- |
| Memory | Private staging and publication in one store instance; volatile |
| RocksDB | One native transaction across participating column families; dependent point reads participate in conflict checking |
| FoundationDB | One retryable native transaction across participating model subspaces, including schema fences and update-log entries |
| IndexedDB | One final native batch under the database's Maryk writer lock or fenced lease; concurrent browser contexts share that boundary |
| Remote | One forwarded request to a supporting backend; every participating model and mutation is authorized first |

See [Atomic requests](../core/docs/query.md#atomic) for construction, limits,
retry receipts, supported operations, and read/update-stream boundaries.

## Inspecting data

Open a local RocksDB or FoundationDB store with the [CLI](../cli/README.md) or
[desktop browser](../app/docs/README.md). The CLI can serve a store over HTTP.
Use the desktop browser or a [Kotlin client](remote/docs/client.md) to connect
to a running endpoint.

## Shared Code

[Store Shared](shared/README.md) provides the common request API, actor routing,
scan optimization and listener lifecycle. Engines implement persistence and
native commit boundaries. Decoded-value caches are request-local; see the
[cache and ownership rules](shared/docs/store-behavior.md#decoded-value-cache).

For synchronization, submit updates in source-version order and await each
call. Stores do not reorder concurrent deliveries or guarantee convergence for
independently retried updates. See [replication ordering](shared/docs/store-behavior.md#replication).

### Consistency and Tests

The [store test module](test/README.md) supplies shared conformance cases for requests,
history, transactions, uniqueness and update flows. Engine-specific tests cover
behavior that depends on native storage or platform constraints.

## Transactions

Atomic requests and transaction scopes share each built-in engine's commit
implementation. Use an atomic request for known writes with initial-state guards;
use a transaction for protected reads, repeated writes, hard deletion or
savepoints. See [Choosing a write boundary](../core/docs/query.md#choosing-a-write-boundary).

All built-in engines expose the [shared serializable transaction contract](../core/docs/query.md#serializable-transactions).
The scope combines queries and mutations across registered models, stages repeated
writes, supports savepoints and rollback, and publishes one native/COW commit.
Remote forwards the backend capability. Revision conflicts are conservative and
explicit; unsupported custom adapters report no transaction capability.
