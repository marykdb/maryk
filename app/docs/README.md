# Maryk App Desktop Guide

## Overview

Maryk App is the desktop UI for Maryk stores.
Use it to inspect models, scan records, edit values, and export/import data.

## First launch: unsigned desktop packages

Current macOS and Windows release packages are not code-signed, so your operating system may block the first launch. On macOS, first try to open the app, then go to **System Settings → Privacy & Security** and select **Open Anyway**. On Windows, a security warning may appear; continue only after confirming that you downloaded the package from the official Maryk release page.

## Prerequisites

- JDK 21+ (the Gradle build uses a Java 21 toolchain).
- Local store or remote HTTP endpoint.
- FoundationDB users: install `libfdb_c` (see `/store/foundationdb/`).

## Run locally

From repo root:

```bash
./gradlew :app:run
```

## First-time workflow

1. Open Stores window.
2. Add a store config (RocksDB / FoundationDB / Remote).
3. Open store.
4. Select model in catalog.
5. Scan/filter/sort records.
6. Open a record.
7. Edit with the form.
8. Save and verify in History tab.

## SQL queries and writes

Open a store and optionally select a model in the catalog. Click **SQL** beside the
time-travel button to open a separate modal. Click **Use selected model** to start a
bounded query for that model, or type SQL directly.
The editor highlights keywords, functions, strings, numbers, comments, and parameters.

- Suggestions include tables, scalar columns, table aliases, keywords, and supported
  functions. Type a prefix or an alias followed by a dot; **Ctrl+Space** also opens
  suggestions. Use **Up/Down** to choose, **Tab/Enter** to insert, and **Escape** to dismiss.
- **Ctrl+Enter** or **⌘+Enter** runs the statement. **Cancel** stops the current execution.
- **Parameters** exposes one typed input per `?`, ignoring question marks inside strings
  and comments. The console infers initial types where possible. Select a type for
  unconstrained parameters. Choose `NULL` for SQL null, and `TEXT` for encoded
  keys or enum names. Text values are supplied directly, without SQL quotes. Use
  **Use empty text** to bind an empty string. Editing the statement clears its parameter values.
- **Explain** shows the prepared read plan without requiring parameter values or executing it.
  Results show column names and types. **Copy TSV** copies the full displayed result with escaped tabs and newlines.
  SQL `NULL` is distinct from the string `'NULL'`.
- Completion statistics show requests, fetched rows, expression work, buffer use, and the
  snapshot version when applicable. On failure or cancellation, displayed rows are explicitly
  marked as partial. Syntax errors link to their editor position. The console identifies
  results from a previous execution when the statement, parameters, or read options change.
- **Snapshot** uses a retained-history snapshot when the connected store supports it.
  The browser's time-travel controls also apply to SQL reads. **Include deleted** exposes
  soft-deleted rows.
  The grid and SQL use the same historical cutoff. The default comes from the store's
  snapshot boundary when available. Stores without a snapshot provider can apply the
  selected cutoff to retained committed records.

Queries are bounded to 10,000 rows, 4 MiB of SQL intermediate data, a separate 4 MiB of
displayed results, and 30 seconds. Exceeding a limit reports an error rather than silently
truncating the query. Closing the modal cancels execution while preserving its draft and
results for reopening. Disconnecting the store clears connection-specific results.

Turn on **Enable writes** to run `INSERT`, `UPDATE`, `DELETE`, `UNDELETE`, or `DELETE HARD`.
Updates and deletes require WHERE and accept bounded SQL predicates. Each statement
uses a serializable autocommit transaction with version guards. Writes cannot run with
time travel, snapshot, or include-deleted read options. Multi-row statements publish
all changes together; RETURNING rows appear in the result table. Cancellation before
commit discards staging. A submitted commit may be uncertain; confirm its outcome
before retrying. Committed SQL changes refresh the browser table and model counts.

An uncertain SQL commit can be resolved with **Resolve commit**. The console blocks
further writes until that retained commit has a confirmed outcome.

The SQL console accepts BEGIN, COMMIT, ROLLBACK, SAVEPOINT, ROLLBACK TO and RELEASE
in write mode. It displays active transaction state; queries and writes see staged
data. Mutation parameters receive defaults from their bound SQL types. Closing the
modal retains the SQL session. Disconnect rolls back staging,
and unresolved or submitting writes must be finished or resolved before changing
stores. Connection guards track the submitted operation even if time travel changes
the console mode, and are checked again before accepting a new connection.
Completion includes SQL language features and suggests collection columns inside
`UNNEST`. See the [query reference](../../sql/docs/queries.md) for supported syntax
and the [write reference](../../sql/docs/writes.md) for mutations and conflict handling.

## Store types

| Store type | Connection details |
| --- | --- |
| RocksDB | Local directory path. Single process lock applies. |
| FoundationDB | Directory path. Optional cluster file. |
| Remote | HTTP or HTTPS URL to CLI `serve`. An HTTP endpoint can use an SSH tunnel. |

Saved configs: `~/.maryk/app/stores.conf`.

## Remote setup (HTTP + optional SSH)

Server side example:

```bash
maryk --exec "serve rocksdb --dir /path/to/store --port 8210"
```

(`--connect` is not needed for `serve` in one-shot mode.)

Then in app:

1. Add store type `Remote`.
2. Set URL (`http://host:8210`).
3. If needed, enable SSH tunnel and set host/user/port/identity.

Notes:

- Remote transport is HTTP. For direct public access, terminate HTTPS/TLS in a
  reverse proxy and forward to a loopback-bound Maryk server. SSH tunneling is
  an alternative for private or administrative access, not the only way to
  encrypt transport.
- If server binds to loopback (`127.0.0.1`) on remote host, set URL to that loopback URL and use SSH tunnel.
- Use the SSH server's address in the SSH host field. Supply a bearer token in a
  separate single-line file when the server requires one.

## UI map

- Stores window:
  - Saved store list.
  - Add/edit/remove/open.
- Browser window:
  - Left: model catalog.
  - Center: data/model tabs.
  - Right: record inspector.
  - Top bar: connection info, actions, panel toggles.
  - Operations menu: migration status, metrics, pause, resume, cancel, and refresh.
  - Stores menu: bring the separate Stores window to the front.

## Data browsing

- Model search with fuzzy match.
- Scan paging.
- Sort by key or index.
- Filters via builder or raw YAML.
- Time travel uses the system time zone. When the clock moves back and a local
  time occurs twice, select the UTC offset for the occurrence you want to view.
  Time travel and version-history exports require a store that retains past versions.
- Pin model fields to columns. Pins are saved per connection and model in
  `column-pins.json` beside the stores configuration. Existing pins are carried
  over when the app first saves them in the new format.
- Row actions: open, edit, copy key/data, export, delete.

## Record inspector

| Inspector tab | Contents and actions |
| --- | --- |
| Data | Structured tree view, search, reference navigation and preview. |
| Raw | YAML, search and copy. |
| History | Version timeline and diff view. |

## Record editor

The form editor provides:

- Typed inputs with inline validation.
- Support for scalar and complex definitions:
  - List / Set / Map / IncrementingMap.
  - Embedded object/values.
  - MultiType (type select + value editing).
  - Reference, bytes, date/time/datetime, enums, numbers, booleans, strings.

## Import / export

- Schema export: JSON, YAML, Proto, Kotlin.
  **Export all models** writes a standalone `maryk_models.json` or
  `maryk_models.yaml` bundle for those formats. The Kotlin export includes the
  dependent declarations alongside the root models so the files can compile together.
- Data export: row/model/all.
  - In time-travel mode, row, model, and all-data exports use the selected
    version boundary. Export is unavailable while the date or time is invalid.
  - History exports use the selected historical cutoff or a point-in-time
    version captured by the store. A current-state export from a versioned store
    without a snapshot provider can use a transaction revision to verify that
    records stayed unchanged during export.
  - Version-history exports include soft-deleted records, deletion changes, and
    retained replication revisions with no field changes.
  - Live model and all-data exports stop and require a retry if the transaction
    revision changes during capture. For a fixed historical cutoff, or when no
    transaction revision is available, the export rechecks the record identities
    and exported contents before publishing. A failed verification leaves the
    previous export available. Cancellation observed before the final file or
    managed revision pointer is replaced also preserves the previous export.
  - Data filenames include a stable model-name suffix so exports from
    separate catalogs stay distinct on case-insensitive filesystems.
  - Protobuf exports describe their original schema, row or model scope,
    and history mode. The import requires the exact source schema. Empty
    model exports retain the same metadata.
- Data import:
  - Auto-detect format/scope.
  - Review the destination model before importing. A recognized export filename
    preselects the matching model.
  - Expects Maryk export structures (metadata + versioned changes where applicable).
  - Rejects fields absent from the target schema before writing any records.
    Re-export nonempty legacy Protobuf files from their original store to
    attach the schema information required for import.
  - History imports require an empty target model in a store that retains full
    history and supports atomic version restore. Each record must start with its
    creation revision. The app replays all records in the file in source-version
    order. Each file covers one model. Use a portable datastore backup to retain
    the atomic grouping of changes across models.
  - Models with incrementing maps require portable history backup and restore.
    Portable history backup preserves allocation history for IDs issued and
    removed within one revision.
  - To import a soft-deleted row, export and import its version history. Current-row
    import rejects soft-deleted inputs before writing.

## Shortcuts

| Shortcut | Action |
| --- | --- |
| Cmd/Ctrl+R | reload scan and model counts. |
| Cmd/Ctrl+B | toggle catalog. |
| Cmd/Ctrl+I | toggle inspector. |
| Esc | close drawer/dialog. |
| Arrow/PageUp/PageDown | move selection. |
| Left/Right on a focused divider | resize a pane or table column. |
| Enter/Space | open selected record. |
| Cmd/Ctrl+click | multi-select. |
| Shift+click | range select. |

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| Cannot open RocksDB | Ensure no other process has the DB open. |
| FoundationDB connect fails | Check `libfdb_c` and the cluster file. |
| Remote connect fails | Verify CLI `serve` is running. Check URL, port and tunnel target. |
| Empty scans | Confirm the selected model and filter expression. |

## Local state paths

| Local state | Location |
| --- | --- |
| Store configs | `~/.maryk/app/stores.conf`. |
| UI prefs (panel/pins) | Java Preferences node `io.maryk.app.ui`. |
