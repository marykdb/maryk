# Local Test Server

For an isolated native backup/restore rehearsal using separate disposable clusters,
see the [recovery drill](backups.md#local-recovery-drill). It runs independently
of the managed test-server lifecycle described below.

On macOS and Linux, Gradle can install and run a local FoundationDB server for JVM
and desktop Native tests. It places tools under `store/foundationdb/bin` and adds
`bin/lib` to the JVM test process's native library paths.

### Gradle Integration

- **Test server lifecycle:** JVM and supported Native test tasks reset the test database, start the server, and stop it afterward. The lease coordinates binary installation, data reset, and shutdown across Gradle invocations in the same checkout.
- **Native client shutdown:** The Native test launcher calls `FDB.instance().shutdown()` after all selected tests finish, before process teardown. Test filters and failure exit codes are preserved. See [process lifecycle](architecture.md#process-lifecycle) for the host application contract.
- **Native target selection:** `allTests` runs JVM tests and the Native suite for the host OS and architecture. Explicit tasks such as `compileTestKotlinLinuxX64` and `linkDebugTestLinuxX64` remain available. Linking requires a C client for the selected target.
- **Tasks:**
    - `installFoundationDB`: installs the release tools and client library.
    - `startFoundationDBForTests`: starts the local server.
    - `stopFoundationDBForTests`: stops the server and cleans data.

### Configuration

- **`FDB_VERSION`:** Selects the server and C client release. The default (`8.0.1`) matches the project dependency. Use the default for Maryk tests. The installer accepts other releases only when it has pinned checksums for them.
- **`FDB_CLEAN_MODE`:** Post‑test cleanup (default `data`). Options:
    - `data`: delete `build/testdatastore/data` (database wiped).
    - `all`: delete `build/testdatastore/data` and `build/testdatastore/logs`.
    - `none`: keep both.
- **Cluster file:** Tests use `store/foundationdb/fdb.cluster` (exported as `FDB_CLUSTER_FILE` for JVM tests). The run script will create it if missing.
- **Ports/paths:** Default listen/public address `127.0.0.1:4500`, data `build/testdatastore/data`, logs `build/testdatastore/logs`.

### Manual Usage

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
