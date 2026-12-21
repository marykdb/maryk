# Local Test Server

On macOS and Linux, Gradle can install and run a local FoundationDB server for JVM
and desktop Native tests. It places tools under `store/foundationdb/bin` and adds
`bin/lib` to the JVM test process's native library paths.

For an isolated native backup/restore rehearsal using separate disposable clusters,
see the [recovery drill](backups.md#local-recovery-drill). It runs independently
of the managed test-server lifecycle described below.

## Gradle Integration

- **Test server lifecycle:** JVM and supported Native test tasks reset the test database, start the server, and stop it afterward. The lease coordinates binary installation, data reset, and shutdown across Gradle invocations in the same checkout.
- **Native client shutdown:** The Native test launcher calls `FDB.instance().shutdown()` after all selected tests finish, before process teardown. Test filters and failure exit codes are preserved. See [process lifecycle](architecture.md#process-lifecycle) for the host application contract.
- **Native target selection:** `allTests` runs JVM tests and the Native suite for the host OS and architecture. Explicit tasks such as `compileTestKotlinLinuxX64` and `linkDebugTestLinuxX64` remain available. Linking requires a C client for the selected target.
- **Tasks:**
    - `installFoundationDB`: installs the release tools and client library.
    - `startFoundationDBForTests`: starts the local server.
    - `stopFoundationDBForTests`: stops the server and cleans data.

## Configuration

- **`FDB_VERSION`:** Selects the server and C client release. The default (`8.0.1`) matches the project dependency. Use the default for Maryk tests. The installer accepts other releases only when it has pinned checksums for them.
- **`FDB_CLEAN_MODE`:** Post‑test cleanup (default `data`). Options:
    - `data`: delete `build/testdatastore/data` (database wiped).
    - `all`: delete `build/testdatastore/data` and `build/testdatastore/logs`.
    - `none`: keep both.
- **Cluster file:** Tests use `store/foundationdb/fdb.cluster` (exported as `FDB_CLUSTER_FILE` for JVM tests). The run script will create it if missing.
- **Ports/paths:** Default listen/public address `127.0.0.1:4500`, data `build/testdatastore/data`, logs `build/testdatastore/logs`.

## Manual Usage

- **Install (macOS/Linux):** `bash scripts/install-foundationdb.sh`.
- **Windows:** The PowerShell installer exits because Maryk does not pin Windows release artifacts for the test runtime.
- **Start/stop (macOS/Linux only):** `bash scripts/run-fdb-for-tests.sh` and `bash scripts/stop-fdb-for-tests.sh` (respects `FDB_CLEAN_MODE`).

The installer verifies official release packages against pinned SHA-256 checksums
before extracting the tools and C client under `bin`. It rechecks cached packages
in `bin/packages` and downloads a fresh copy if verification fails.

## Binding development and performance probes

Run the JVM suite from the repository root:

```bash
./gradlew :store:foundationdb:jvmTest
```

To test a sibling binding checkout before publishing its release, pass an explicit
source path. The development adapter compiles those sources with Maryk's verified
toolchain; normal builds keep using the pinned Maven dependency.

```bash
./gradlew -PfoundationDbBindingsPath=../foundationdb-multiplatform :store:foundationdb:jvmTest
```

For native development, first run `downloadFoundationDbHeaders` in the binding
checkout. `:store:foundationdb:runFoundationDBPerformanceProbe` runs opt-in local
comparisons for streaming modes, unique-owner lookup, bulk import and rebuilding.
It validates results and reports timings without flaky timing assertions.

## Field chunk widths

```bash
./gradlew :store:foundationdb:runFoundationDBClusterMemoryProbe --args=fields
```

This opt-in JVM probe uses three temporary loopback processes, the SSD storage
engine, three distinct machine and zone IDs and double replication. It checks
cluster health before sampling. Run on an idle host without competing builds.
Omit `--args=fields` for the separate memory probe.

Each client owns one key. A cycle replaces a FlexBytes field, gets the full
record and gets only its short label. Both responses are checked. Setup,
payload generation and hard deletion run outside the timed batches. The
probe crosses three seeded payload sizes (120,000, 250,000 and 786,432 bytes)
with one and four concurrent clients and history off and on. Each width runs
one warm-up batch and six measured batches in rotating order, with four
cycles per client per batch. A complete run measures 4,320 cycles.

`width_probe` reports per-scenario throughput, raw batch times in microseconds
and median and p95 times for each operation. `width_summary` weights the
12 scenarios equally using the geometric mean of cycles per second. Inspect
each workload before tuning. The test uses random payloads, a single host
and independent keys. Remote latency, host failures and hot-key contention
require separate measurements. Keep timing thresholds out of correctness
tests. `FieldChunksTest` enforces row counts, payload growth, read budgets,
projection behavior and sharing with history.

The 96 KiB default led both runs with the current layout checks on a local
ARM64 host using FoundationDB 8.0.1. The geometric means across those runs
were 61.2, 73.1, 84.1, 95.4, 95.6 and 97.2 cycles/s for 10,000 bytes and
16, 32, 64, 80 and 96 KiB respectively. The three largest widths were close.
At four clients, 96 KiB led for the 786,432-byte field while 64 KiB led for
250,000 bytes. A 786,432-byte value plus its one-byte tag needs nine rows
at 96 KiB versus thirteen at 64 KiB. Readers use the width recorded per
value, so no rewrite is required. The inline limit remains 100,000 bytes.
