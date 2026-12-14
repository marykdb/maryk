# Maryk CLI

Use the Maryk CLI to browse or edit a RocksDB or FoundationDB store, run a
single command from a shell, or serve a store over HTTP. For an existing
Maryk HTTP endpoint, use the [desktop browser](../app/docs/README.md)
or a [Kotlin client](../store/remote/docs/client.md).

## Status

The CLI supports interactive browsing and editing:
- Connect to RocksDB or FoundationDB stores.
- List models, inspect schema, and fetch records.
- Scan through records with keyboard navigation and inline actions.
- Run bounded SQL queries with `sql SELECT ...` or `sql --file report.sql`, serializable mutations with `sql --write ...`, and interactive BEGIN/COMMIT sessions with savepoints; see the [command reference](docs/commands.md) and [SQL guide](../sql/README.md).
- Edit records with `set`, `unset`, `append`, and `remove`, and save/load snapshots.

## Getting Started

Build the JVM launcher from the project root, then run it directly in your terminal:

```bash
./gradlew :cli:installJvmDist
./cli/build/install/cli-jvm/bin/maryk
```

On Windows, run `cli\build\install\cli-jvm\bin\maryk.bat` after installing the JVM distribution.

For a native executable, extract the [release ZIP](https://github.com/marykdb/maryk/releases) for Linux x64 or macOS ARM64
(Apple Silicon) and run `bin/maryk`. To smoke-test a local build, run the Gradle
task for your host:

```bash
./gradlew :cli:runReleaseExecutableLinuxX64
./gradlew :cli:runReleaseExecutableMacosArm64
```

The run tasks print help and exit in a non-interactive environment.

Once running interactively, type `help` to see the available commands, or `help <command>` for detailed usage. Use `Ctrl+C` to exit the session.

### Connecting to a store

- RocksDB: `connect rocksdb --dir /path/to/rocksdb`
- FoundationDB: `connect foundationdb --dir maryk/app/store [--cluster /path/to/fdb.cluster]`

For RocksDB, add `--sync-wal` to `connect`, `--connect` or `serve` if each
commit must wait for a write-ahead log sync. This applies to the current
connection. See [RocksDB write acknowledgements](../store/rocksdb/documentation/configuration.md#write-acknowledgements).

### Serving a store over HTTP

```text
serve rocksdb --dir ./data --host 127.0.0.1 --port 8210
```

Keep the server loopback-bound behind TLS termination or use SSH tunneling.
Bearer authentication does not encrypt traffic. See the [serve reference](docs/commands.md#serve)
for authentication, configuration files and remote-binding options.

## Development Notes

- Commands are registered through `CommandRegistry` and return structured output so the UI can render consistently.
- The CLI uses a lightweight command line parser for command arguments; SQL commands preserve SQL quotes and comments for the SQL parser.
- Tests live in `cli/src/commonTest/kotlin` and can be executed via `./gradlew :cli:jvmTest`.

## Commands

Run `help` or `help <command>` for usage. The [command reference](docs/commands.md)
covers connections, schema inspection, records, SQL and migrations.

For the [first store tutorial](https://maryk.io/tutorials/first-store/#keep-the-records-on-disk),
close the tutorial program and any other process using the RocksDB directory.
Start `maryk` in the project directory and run these commands interactively.

```text
connect rocksdb --dir ./people.db
list
scan Person --show firstName,lastName --limit 10
```

### Adding records

For a store that defines a `Client` model, supply the data in a YAML file.

```text
add Client ./client.yaml
```

See [add](docs/commands.md#add) for metadata, explicit keys, batches and stdin.

## One-shot mode

After closing the interactive session, run a single command from your shell.

```bash
maryk --connect rocksdb --dir ./people.db --exec "list"
maryk --connect rocksdb --dir ./people.db --exec "sql SELECT firstName, lastName FROM Person LIMIT 10"
```

See [one-shot mode](docs/commands.md#one-shot-mode) for supported commands and viewer restrictions.

## Interactive viewers

### Get viewer

Open a record with `get <model> <key>`. Edits apply immediately.
See [record controls](docs/commands.md#get-viewer) for editing, import and export.

### Scan viewer

Use `scan <model>` to browse records. See [scan controls and options](docs/commands.md#scan-viewer)
for paging, filtering, selection and history.

## Docs

The [command reference](docs/commands.md) owns detailed usage and options.
For SQL commit recovery, see [SQL commands](docs/commands.md#sql).
