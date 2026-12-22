# Maryk IndexedDB Store

Persistent browser store for Maryk JS and WasmJS apps.

Targets:

- JS browser
- WasmJS browser

The store uses real IndexedDB object stores, keys, key ranges, transactions, and cursor scans. It does not execute requests by loading data into `InMemoryDataStore`.

## Use

Open the store with the data models used by the app:

```kotlin
suspend fun openStore() = IndexedDbDataStore.open(
    databaseName = "my-maryk-store",
    dataModelsById = mapOf(1u to Person),
    keepAllVersions = true,
    keepUpdateHistoryIndex = true,
)
```

Enable history only when the app needs `toVersion`, `getChanges`, `scanChanges`, `getUpdateHistory`, or `scanUpdateHistory` semantics. History adds extra IndexedDB rows for snapshots, indexes, uniques, changes, and update-history scans.

## Documentation

- [Architecture](docs/architecture.md)
- [Storage layout](docs/storage.md)
- [Migrations and browser contexts](docs/migrations.md)

## Main Capabilities

- Current `add`, `change`, `delete`, `get`, `scan`, `getUpdates`, `scanUpdates`.
- Table scans over IndexedDB key cursors.
- Index scans over Maryk-encoded secondary index rows.
- Unique lookups over direct IndexedDB gets.
- Historic `toVersion` get/table/index/unique reads when `keepAllVersions` is enabled.
- `getChanges`, `scanChanges`, `getUpdateHistory`, and `scanUpdateHistory` over durable history rows.
- Sensitive value encryption through the shared Maryk field encryption provider API.
- Browser-native WebCrypto AES-GCM/HMAC-SHA256 provider for JS and WasmJS.
- Metadata-backed startup migration with safe-add handling, index backfill, and
  persisted `Partial`/`Retry` resume state across database reopens.
- JS and WasmJS test coverage through `fake-indexeddb`.

## Important Limits

`getUpdateHistory(key, ...)` and `scanUpdateHistory(...)` return finite,
newest-first pages of record-version entries using `UpdatesResponse.nextCursor`.
Both require `keepAllVersions` and `keepUpdateHistoryIndex`. Filters use values
at each event version before the returned selection is applied. See
[history paging](../../core/docs/query.md#getscan-update-history) for bounds,
continuation, and hard-delete retention limits.

- Mutations use a renewable fenced writer lease across browser contexts and an
  exclusive Web Lock where available, then commit through native `readwrite`
  batches. A reopen after a writer crash can wait for the lease to expire.
  Snapshot capture includes
  commits from other tabs. See [consistency](docs/architecture.md#mutation-consistency).
- Interrupted or partial migrations persist their progress and resume on reopen.
  See the [migration guide](docs/migrations.md) for callback and recovery rules.
- After a pending migration or schema change in another context, existing contexts
  reject reads and writes and live listeners stop. Reopen with current models.
  See [migration behavior](docs/migrations.md) for callback and resume rules.
- Historic value, change and update scans resolve index markers in bounded windows. Variable-width keys sharing a prefix may require additional cursor passes to preserve order and tombstones.
- Browser quota, eviction, private browsing behavior, and blocked upgrades are browser operational concerns.

JavaScript `Number` values can canonicalize NaN payloads before Maryk receives
them. Use Wasm when arbitrary supplied NaN bit patterns must survive value and
query round trips; see [numeric identity](docs/storage.md#current-values-and-allocation).

## Tests

Focused checks:

```bash
./gradlew :store:indexeddb:jsNodeTest
./gradlew :store:indexeddb:wasmJsNodeTest
```

Browser checks when available:

```bash
./gradlew :store:indexeddb:jsBrowserTest
./gradlew :store:indexeddb:wasmJsBrowserTest
```

Set `MARYK_INDEXEDDB_WEBKIT=1` to run the same suites in WebKit alongside
Chrome and Firefox. This uses the Playwright installation in `browser-smoke`
and its matching WebKit binary. With `CHROME_BIN` set, Playwright also launches
the selected Chrome executable for this matrix. The browser CI job enables all
three engines.

For a single class, include its package and the trailing method wildcard.
An unmatched filter can return success with zero tests. Check the execution
count in the report.

```bash
./gradlew :store:indexeddb:jsBrowserTest --tests 'maryk.datastore.indexeddb.AtomicStagingTest.*'
```

To find a slow test, use the browser's own timer. Gradle can receive start
and finish events together, which makes the elapsed time in its XML misleading.
CI uploads `build/karma-diagnostics/` in each browser test report. For a local
run, set `MARYK_KARMA_DIAGNOSTICS_DIR` to an empty directory before testing.
Each `*.timings.jsonl` file records completed tests for one browser. List the
ten longest tests with [jq](https://jqlang.org/).

```bash
jq -sr 'map(select(.durationMs != null)) | sort_by(-.durationMs) | .[:10][] |
  [.durationMs, .target, .browser, .test] | @tsv' "$MARYK_KARMA_DIAGNOSTICS_DIR"/*.timings.jsonl
```

An interrupted run can lose the last partial batch of timings. Use the Gradle
results and suite checks to confirm which tests passed.

The process recovery test starts a disposable Chromium profile, kills its
browser while an IndexedDB atomic write is pending and again after an
acknowledged commit, then reopens each profile to check the rows, indexes and
receipt. It also kills the browser after a durable source-removal checkpoint
in storage conversion and after secondary-index repair invalidates coverage.
Reopening must recover the values and indexes, including historical index
results after repair. Run it separately from the browser suite.

```bash
./gradlew :store:indexeddb:jsTestTestDevelopmentExecutableCompileSync
npm ci --prefix store/indexeddb/browser-smoke
node store/indexeddb/browser-smoke/indexeddb-process-recovery.mjs
```

Set `CHROME_BIN` to use an installed Chrome executable. Otherwise install
Playwright Chromium in the browser-smoke environment.

## Sensitive field indexes

Sensitive properties cannot contribute to primary keys or secondary indexes,
including composite and transformed indexes. Use a separate explicit blind-index
field for search. Custom indexes without a dependency contract are rejected when
sensitive properties are present. Existing plaintext key/index bytes from an unsafe
older definition are not erased by startup validation; recover data into a fresh
store with safe definitions and retire old database copies and backups.


## Serializable transaction scopes

New receipts in stores with sensitive models encrypt their request fingerprint and response with the contextual field provider. Existing receipts and browser backups retain their earlier bytes and need a separate migration or retirement. Sensitive fields inside collection members, variants or recursive embedded paths are rejected when the store opens.

IndexedDB previews replay against a private byte-store overlay while the fenced
writer lease protects Maryk data writers. Commit publishes the final byte batch,
revision and receipt in one native readwrite transaction. No browser transaction
is held across application suspension. Custom byte-store adapters must implement
the atomic writer-fencing contract before advertising support.

The [shared contract](../../core/docs/query.md#serializable-transactions) describes
read-your-own-writes, savepoints, conservative revision conflicts, deadlines and
commit resolution.


For optional SQL queries and writes, see the [SQL guide](../../sql/README.md).

## Upgrading existing stores

Opening a supported older store runs storage-format conversion before
application schema migrations. Stop old writers, retain a recoverable source copy,
and read the [storage upgrade guide](../shared/docs/storage-format-upgrades.md)
before rollout. Some legacy collection/allocation states require authoritative
recovery; do not remove upgrade metadata to bypass a failure.

## Snapshot boundaries

With retained history, `captureSnapshotVersion()` reserves up to 256 logical
ticks under the browser writer fence. Only the reserving connection can use
the remaining ticks. Each reuse checks the durable commit clock directly in
IndexedDB. Another tab's reservation or commit invalidates the range even if
notifications are disabled. The next reservation rechecks the clock inside
the writer fence. Closing a connection can leave gaps in the version sequence.

## Portable backup and restore

Use `backupState` / `restoreState` for current application data without requiring
source history. Use `backup` / `restore` when retained revisions must survive;
that mode requires history on source and target. A state restore target must be
isolated, empty and history-disabled. See the [shared backup guide](../shared/docs/backup-restore.md)
for examples, consistency rules, backend support and native alternatives.
