# CLI commands

Use `maryk` interactively to browse records, or pass `--exec` to run a
single command from the shell. Run `help <command>` for the options
available in your installed version.

## Global commands

| Command | Action |
| --- | --- |
| `help [command]` | show available commands or details for one command. |
| `connect` | connect to a store. |
| `serve` | serve a store over HTTP. |
| `disconnect` | close the current store connection. |
| `list` | list available data models. |
| `model [--with-deps] [--key-index-format] [<name\|id>]` | render the schema for a model. |
| `model --all [--with-deps] [--key-index-format]` | render schemas for all models. |
| `add <model> <file> [--yaml\|--json\|--proto] [--meta] [--key <base64>]` | add a new record from a file. |
| `get <model> <key> [--include-deleted] [subcommand ...]` | fetch a record and open the viewer, or run a record action inline. |
| `undelete <model> <key> [--if-version <n>]` | restore a soft-deleted record. |
| `changes <model> <key> [options]` | show versioned changes for a record. |
| `scan <model> [options]` | browse records in a scrolling list. |
| `sql [options] SELECT ...` or `sql [options] --file <path>` | run a bounded SQL query; `--write` enables row mutations. |
| `migrations [status\|pause\|resume\|cancel]` | inspect or control managed migrations. |

## Quick example

After running the [first store tutorial](https://maryk.io/tutorials/first-store/#keep-the-records-on-disk)
with RocksDB, close any process using the directory. Start `maryk` from
the project and enter the following commands at its prompt.

```text
connect rocksdb --dir ./people.db
list
scan Person --show firstName,lastName --limit 10
```

The scan shows the current name, Jane Lee. Use the key in that row with
`changes Person <key>` to see the earlier name, Jane Doe.

## One-shot mode

These shell examples use a separate store at `./data` with a `Client`
model. The `add` example writes a record to that store.

```bash
maryk --connect rocksdb --dir ./data --exec "list"
maryk --connect rocksdb --dir ./data --exec "model Client"
maryk --connect rocksdb --dir ./data --exec "add Client ./client.yaml"
maryk --exec "serve rocksdb --dir ./data --port 8210"
```

Notes:
- `--connect` is optional for commands that do not require an existing connection (for example `serve` or `help`).
- `--exec` is parsed like CLI input (quotes supported).
- `get` without a subcommand prints the record directly. Commands that require an interaction, such as `connect` without args, are rejected.
- Pass `--help` to print CLI usage. Other command-line arguments require `--exec`.
- `scan` in one-shot mode returns a single page (respecting `--limit`) as plain output.
- In the interactive CLI, long command results and diagnostics open a scrollable viewer. This includes per-record results from a batch `add`.
- Use `get <model> <key> <subcommand ...>` to run `save`, `load`, `set`, `unset`, `append`, `remove`, or `delete` without entering the viewer.

## SQL

SQL runs against the connected store. The command preserves SQL string literals, quoted names, and comments:

```text
sql SELECT name FROM Person WHERE name LIKE 'A%' ORDER BY name LIMIT 20
sql SELECT category, COUNT(*), SUM(amount) FROM Invoice GROUP BY category
sql --file ./report.sql
maryk --connect rocksdb --dir ./data --exec "sql SELECT COUNT(*) FROM Invoice"
```

Options: `--snapshot`, `--to-version <n>`, `--include-deleted`, and `--no-table-scan`.
Choose at most one consistency option (`--snapshot` or `--to-version`). Use `--` before SQL that starts with a line comment, for example `sql -- -- report` followed by a newline and `SELECT 1`; a SQL file can start with comments directly.
Versioned reads require retained history and an authoritative snapshot provider. Table scans are enabled by default in the CLI, with at most 10,000 result rows and 8 MiB of logical buffered data. Query files accept UTF-8 with an optional byte order mark and are limited to 64 KiB. Output uses tab-separated columns, quotes strings, renders SQL `NULL` explicitly, and escapes control characters and Unicode line separators.

Parameters are available through the Kotlin SQL API. In the CLI, use SQL literals or a file. Add `--write` to execute bounded `INSERT`, `UPDATE`, `DELETE`, `UNDELETE`, or `DELETE HARD` statements:

```text
sql --write INSERT INTO Person (name, age) VALUES ('Ada', 37)
sql --write UPDATE Person SET nickname = NULL WHERE __key = '<encoded-key>' AND __version = 12345
sql --write --file ./mutation.sql
```

Each statement uses a serializable autocommit transaction, supports bounded predicates and RETURNING, and commits all affected rows together. Optional scalar properties can be set to `NULL`. The CLI prints confirmed affected rows and structured failures. An uncertain commit retains its transaction in the interactive session. Use `sql --resolve-commit` to check the outcome before retrying. In one-shot mode, verify the committed state before retrying an uncertain write. `--write` cannot be combined with `--snapshot`, `--to-version`, or `--include-deleted`. Schema changes remain Maryk operations. See the [SQL module](../../sql/README.md) for types, guards, limits, and supported syntax.


SQL transaction commands retain a session on the current interactive connection.
Use `sql --write BEGIN`, followed by queries and `--write` mutations, then
`sql --write COMMIT` or `sql --write ROLLBACK`. SAVEPOINT, ROLLBACK TO and RELEASE
are supported. Querying staged data does not require --write. Mutations require --write even
inside an active transaction and are rejected before execution otherwise. Disconnect rolls
back staging; resolve uncertain commits before disconnecting or replacing the
connection. BEGIN fixes the table-scan policy for that transaction. One-shot
transaction commands are rejected because they cannot retain a session.
The `sql>` prompt marks an active transaction. Use SQL for record reads and
writes until it ends. The `sql pending>` prompt marks a commit awaiting resolution.
Run `sql --resolve-commit` to resume after an uncertain explicit `COMMIT`.
The CLI displays the available backend details when a commit is rejected.

See the [query reference](../../sql/docs/queries.md) for supported SQL syntax,
including catalog discovery, windows and collection expansion, and the
[write reference](../../sql/docs/writes.md) for joined mutations and conflict handling.

## Connect

```text
connect rocksdb --dir /path/to/rocksdb [--sync-wal]
connect foundationdb --dir maryk/app/store [--cluster /path/to/fdb.cluster]
```

Both commands require an existing Maryk store with stored model definitions.

RocksDB defaults to an asynchronous write-ahead log. Add `--sync-wal` to wait
for a log sync before each commit succeeds. This adds latency and applies
only to that open connection. Use the same option each time you connect,
including in one-shot mode.

```text
maryk --connect rocksdb --dir ./data --sync-wal --exec "add Client ./client.yaml"
```

See [write acknowledgements](../../store/rocksdb/documentation/configuration.md#write-acknowledgements)
for the limits of this guarantee.

For FoundationDB, `--cluster` takes precedence over `FDB_CLUSTER_FILE`.
When neither is set, the CLI uses `store/foundationdb/fdb.cluster` if it exists
in the working directory. Otherwise, the FoundationDB client locates its default
cluster file.

Opening an existing FoundationDB store preserves its retained history and
update-history index settings. If an index is being rebuilt, retry after the rebuild.

## Serve

Serve a local store over HTTP (Ktor):

```text
serve rocksdb --dir ./data --host 127.0.0.1 --port 8210
serve foundationdb --dir maryk/app/store --cluster /path/to/fdb.cluster --port 8210
MARYK_BEARER_TOKEN=replace-with-a-secret maryk --exec "serve rocksdb --dir ./data --host 127.0.0.1 --bearer-token-env MARYK_BEARER_TOKEN"
serve rocksdb --dir ./data --host 127.0.0.1 --bearer-token-file ./maryk-token
printf '%s' 'replace-with-a-secret' | maryk --exec "serve rocksdb --dir ./data --host 127.0.0.1 --bearer-token-stdin"
```

Config file:

```text
store: rocksdb
dir: ./data
host: 127.0.0.1
port: 8210
bearer-token-env: MARYK_BEARER_TOKEN
```

```text
serve --config ./serve.conf
```

Use `serve rocksdb --dir ./data --sync-wal` or add `sync-wal: true` to the
RocksDB configuration file to require a synced log. If the CLI already has
that database open in asynchronous mode, disconnect before starting the
server. Serving an existing connection keeps its write settings.

Save configuration files and bearer token files as UTF-8. Configuration files
may start with a UTF-8 byte order mark. Use matching single or double quotes
around a value to preserve leading or trailing whitespace or a literal quote.

To configure bearer authentication, choose one of `--bearer-token-env <name>`, `--bearer-token-file <path>`, or
`--bearer-token-stdin` (the same `bearer-token-env`, `bearer-token-file`, and
blank `bearer-token-stdin:` config keys are supported). `--bearer-token <token>`
remains available for compatibility but warns because command-line arguments can
be visible to other local users and process monitors.

Notes:
- Serves the [Remote HTTP protocol](../../store/remote/docs/protocol.md).
- Provide an existing Maryk store with stored model definitions.
- `serve` blocks the CLI session until the server is stopped.
- `serve` is available in JVM and native desktop binaries.
- Pipe `--bearer-token-stdin` to `maryk --exec`. In the interactive CLI, use a token file or environment variable. The CLI reads at most 16 KiB from a token file or stdin.
- `serve foundationdb` uses the same cluster file defaults as `connect foundationdb`.
- Loopback is the default and requires no authentication.
- Non-loopback plaintext binds require the explicit unsafe `--allow-insecure-remote-binding` opt-in, even with `--bearer-token`.
- Bearer authentication does not encrypt traffic; use TLS termination or SSH tunneling outside localhost.

## Model

```text
model [--with-deps] [--key-index-format] [<name|id>]
model --all [--with-deps] [--key-index-format]
```

Options:
- `--with-deps` includes dependent definitions.
- `--key-index-format` prints key/index format details.
- `--all` renders every model in the connected store.

When the output viewer is shown, `save` supports YAML/JSON/PROTO, plus Kotlin output:
- `save <dir> --kotlin --package <name>` (generates Kotlin files)
- `save <dir> --no-deps` (export without dependencies)

Multi-file saves (Kotlin or `--meta`) publish a complete revision under
`<dir>/.maryk-export/` by default. Use `--legacy-direct` only for consumers
that require files directly in `<dir>`.

When you load a file under `.maryk-export/revisions/<id>/`, the CLI checks
the bytes against that revision's `manifest.sha256` before applying any values.
This also covers the metadata file and model definitions supplied for legacy
ProtoBuf input. If the check fails, use an intact copy. To edit an exported
record intentionally, copy it outside the revision directory and edit the
copy. Standalone files and standard input have no manifest check.

## Migrations

```text
migrations status
migrations pause <model>
migrations resume <model>
migrations cancel <model> [reason]
```

The CLI migration command works with local RocksDB/FoundationDB stores. Remote
Store authorization and migration administration are available to programmatic
server integrations, but the CLI currently has no Remote migration-admin
connection path. Status includes phase, attempt, estimated completion time, and
counters when available.

## Add

Add a new record from a file:

```text
add <model> <file> [--yaml|--json|--proto] [--meta] [--key <base64>]
```

Examples:

```text
add Client ./client.yaml
add Client ./client.meta.yaml --meta
add Client ./client.yaml --key AbCdEf123
maryk --connect rocksdb --dir ./data --exec "add Client - --yaml" < ./client.yaml
```

Notes:
- Format defaults to YAML.
- `--meta` expects a metadata file saved via `save --meta`; its key is used (version/deleted flags are ignored).
- If `--key` is omitted, the key is derived from the values (UUIDv4/UUIDv7 keys generate a new key).
- `--key` must match the metadata key when `--meta` is used.
- YAML/JSON files can contain a list of objects to add multiple records.
- With `maryk --exec`, use `-` as the file path to read from stdin. In the interactive CLI, pass a file path.
- Protobuf record files carry their source schema identity. For older bare Protobuf files, use `--proto --legacy-proto-schema <yaml>` with the original model and its dependencies exported from the source store. The same option is available for `load`.

## Reference paths

Many commands take property references (for `set`, `show`, `select`, `order`, etc.). Use dot notation:

| Reference path | Selects |
| --- | --- |
| `info.name.firstNames` | nested fields |
| `addresses.@0` | list item at index 0 |
| `addresses.*` | list/map wildcard |
| `moment.*ShiftMetaDataType.executor` | multi-type list/map with type name |

For `select`, nested paths such as `embeddedValues.value` build a graph. Selecting
an entire parent includes its children, even when a child is also listed.
Use `map[key]` for graph map-entry selection. Comma-separated path lists preserve
commas inside brackets: `--select "entries[a,b].first,details.second"`.
The App and CLI share the same parser.
For `order`, `$key` selects primary-key order and `-$key` reverses it.

## Get viewer

When `get` returns data, you enter a viewer with scrolling output.
The viewer shortens very long lines. Use `save` to export the complete record.
Paging follows the current terminal size and becomes available if an edit or a load expands the record.

Commands:

| Viewer command | Action |
| --- | --- |
| `save <dir> [--yaml\|--json\|--proto] [--meta] [--legacy-direct]` | export the record. |
| `load <file> [--yaml\|--json\|--proto] [--if-version <n>] [--meta]` | apply values from a file. |
| `set <ref> <value> [--if-version <n>]` | set or replace a value. |
| `unset <ref> [--if-version <n>]` | clear a value. |
| `append <ref> <value> [--if-version <n>]` | append to a list or add to a set. |
| `remove <ref> <value> [--if-version <n>]` | remove from a list or set. |
| `delete [--hard] [--if-version <n>]` | soft delete (default) or hard delete. |
| `undelete [--if-version <n>]` | restore a soft-deleted record. |
| `close` (when opened from a scan) | return to the scan list. |
| `q\|quit\|exit` | leave the viewer. |

If the viewer was opened from a scan, `close` returns to the scan list.
A successful deletion closes the record viewer and refreshes the scan list when present.

One-shot examples:

```text
maryk --connect rocksdb --dir ./data --exec "get Client AbCdEf123 save ./out --yaml"
maryk --connect rocksdb --dir ./data --exec "get Client AbCdEf123 set info.name.nickname \"Captain Jasper\""
```

Notes:
- Values are parsed as Maryk YAML scalars for the referenced type.
- Strings do not require quotes, but quoting is recommended for spaces or YAML special characters.
- Use `--` before a value beginning with `--`, for example `set info.name.nickname -- --example`.
- Edits, loads, deletes, and restores check the revision read by `get`. If it changed, reopen the record and review the current values before retrying.
- If the CLI reports an unknown write outcome, check the record with `get <model> <key> --include-deleted` and inspect `changes <model> <key>` before repeating the command. The first attempt may have taken effect.
- `--if-version` checks the specified revision. Without this option, `load --meta` checks the revision from the saved metadata when present.
- `load` applies supplied fields and creates missing embedded records. It can switch
  the active type when the schema allows it. Omit a field to leave it unchanged.
  To clear a field, use `unset`. Explicit `null` fields in JSON or YAML cause the load to fail.
- `append`/`remove` only support list or set references.
- Use `get --include-deleted` to access soft-deleted records.
- Use `get <model> <key> load -` with `maryk --exec` to read from stdin. In the interactive viewer, pass a file path.

## Scan viewer

The scan viewer shows one record per line, with a leading `>` for the selected row.
Interactive scan rows are shortened to fit the terminal width.
Additional pages resume with the datastore-issued opaque cursor, so index-ordered
paging stays stable when the previous boundary record changes. Records already
shown keep their position until the scan refreshes. Pages containing only those
records are skipped.
A scan with `--to-version` is read-only. Its `get` and `save` actions use the same
version as the scan.
Historical exports include `.at-<version>` in the filename so they can coexist
with the current record export in the same directory.
Rows included by `--include-deleted` are marked `[deleted]` when soft-deleted.
The scan refreshes the loaded pages after edits, deletions, and restores. It
keeps the selected record when it is still in those pages. If a `show` or
`filter` request fails, the last successful view remains visible.

Navigation:

| Navigation | Action |
| --- | --- |
| Up/Down | move the selection |
| PgUp/PgDn | page |
| Home/End | jump to start/end |

Commands:

| Scan command | Action |
| --- | --- |
| `get` | open the selected record in the viewer. |
| `show <ref,...>` | choose fields to display (also updates the select graph). |
| `filter <expr>` | add another `where` clause (Maryk YAML format). |
| `save <dir> [--yaml\|--json\|--proto] [--meta] [--legacy-direct]` | export the selected record. |
| `load <file> [--yaml\|--json\|--proto] [--if-version <n>] [--meta]` | apply values to the selected record. |
| `delete [--hard] [--if-version <n>]` | soft delete (default) or hard delete. |
| `undelete [--if-version <n>]` | restore a soft-deleted record. |
| `close` | leave the scan viewer. |
| `q\|quit\|exit` | leave the scan. |

Saves from a live scan require the selected revision. Loads, deletes, and
restores check that revision by default. If the record changed since the scan,
use `get` to review the current values before saving or making changes.
A delete confirmation retains the key and revision of the row chosen when prompted.

Filtering examples (Maryk YAML tags):

```text
scan Client --where "!Equals { info.name.familyName: \"Smith\" }"
scan Client --where "!And
  - !Equals { info.status: \"Active\" }
  - !GreaterThanEquals { info.age: 21 }"
```

Ordering examples:

```text
scan Client --order info.name.familyName
scan Client --order -info.name.familyName
scan Client --order info.name.familyName:desc
```

Scan options (from the `scan` command):
| Option | Effect |
| --- | --- |
| `--start-key <base64>` | Start scanning from this key. |
| `--limit <n>` | Page size per fetch (default 100). |
| `--include-start` / `--exclude-start` | Include the start key (default), or exclude it. |
| `--to-version <n>` | Scan as of a version. |
| `--include-deleted` | Include soft-deleted records. |
| `--where <expr>` | Filter expression in Maryk YAML. |
| `--order <ref,...>` | Order by references; prefix with `-` for descending order. |
| `--select <ref,...>` | Fetch only these fields. |
| `--show <ref,...>` | Show these fields first. |
| `--max-chars <n>` | Maximum characters per row (default 160). |

## Undelete

```text
undelete <model> <key> [--if-version <n>]
```

Restores a soft-deleted record.

## Changes

```text
changes <model> <key> [--from-version <n>] [--to-version <n>] [--limit <n>] [--include-deleted]
```

Examples:

```text
changes Client AbCdEf123 --from-version 10
changes Client AbCdEf123 --include-deleted --limit 100
```

Notes:
- `--limit` accepts 1 through 1000 stored versions per property (default 1000). The output can contain more record version groups because different properties change at different versions and creation is recorded separately.
- A store without retained history requires `--limit 1` and does not support `--to-version`.
- Use `--from-version` and `--to-version` to narrow the history. The start version must be at or before the end version.
- The interactive CLI shortens very long lines. Use `maryk --exec` for complete output.
