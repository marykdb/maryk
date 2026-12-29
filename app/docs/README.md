# Maryk Data Browser

Open a Maryk store to inspect its schema, filter records and compare revisions.
You can also edit data, run SQL, or move records between stores.

Download the desktop app for your platform from [Maryk releases](https://github.com/marykdb/maryk/releases).
This guide follows the current source tree. Some controls may differ in an earlier release.

[![Open the full-size browser view. The catalog has Book selected, the grid lists twelve books and the inspector shows the selected book, Kindred.](../../website/public/images/library-browser.png)](../../website/public/images/library-browser.png)

## First-time workflow

Start with the [desktop app](https://github.com/marykdb/maryk/releases) and an
existing Maryk store. If you need sample data, run the
[RocksDB example](https://maryk.io/tutorials/first-store/#keep-the-records-on-disk)
once. It creates `people.db` in the example project.

**If the app opens on the store list**, choose **Add store** even on the first launch. Choose **Save**,
then click the saved connection in **Stores** to open it. In **History**, the
comparison button is called **Diff**. The steps below describe the current source.

1. Close any process using the RocksDB directory, including a running CLI session.
2. In **Stores**, choose **RocksDB**. If you already have saved connections, choose
   **Add store** first. Enter a connection name and select the database directory itself.
   For the example, select `people.db` inside the project.
3. Choose **Save and open**. The app reads the models stored in the database.
   Choose **Save** if you want to connect later.
4. Choose a model in the **Catalog**. The store and model names stay in the top bar when you hide the catalog.
5. Select a row in **Data** to see its fields in the inspector. Use **Raw** to copy YAML
   or **History** to compare the revisions the store retains.

If you followed the [First Store Tutorial](https://maryk.io/tutorials/first-store/#keep-the-records-on-disk),
open `people.db`, select **Person** and
look for Jane Lee. With version retention enabled, you can see the earlier name, Jane Doe.
See [In Practice](https://maryk.io/in-practice/#app-workflow) for a screenshot and the equivalent CLI commands.

## Choose a connection

| Type | What to enter |
| --- | --- |
| RocksDB | Select an existing local Maryk database directory. RocksDB holds an exclusive process lock. |
| FoundationDB | Enter the logical directory in the cluster, such as `maryk/app/store`. Optionally choose a cluster file. Install [the FoundationDB client library](../../store/foundationdb/README.md) first. |
| Remote | Enter the HTTP or HTTPS URL of a Maryk server. Use the SSH option for a loopback server on another host. |

The browser cannot open an in-process Memory store or a browser's IndexedDB database directly.
For a running RocksDB server, use **Remote** to avoid competing for its lock.

Each saved connection opens in its own window. Choose **Stores → Show Stores** to
return to the list. With more than five connections, press **Cmd/Ctrl+F** to search
by name, type or location. Press **Enter** to open a single match. Close a
connection's browser window before using its menu to edit
or remove the saved settings. Removing a connection leaves the database in place.

## Browse records

- **Catalog** searches model names by matching letters in order. Press **Cmd/Ctrl+F**
  to focus the search and **Enter** to select a single match. The badge counts active
  records, ignoring the grid filter and soft-deleted rows. `100+` means more than 100.
- **Data** loads more rows as you scroll. A plus sign after the grid count means more
  results are available. Choose **Filter** to [narrow the results](#filter-records). Use **Sort by**
  to choose a key or index and the arrow to reverse direction.
- **Columns** pins fields for this connection and model. Key and index fields already
  have columns. The first time you open a model, the browser also pins up to three
  name or title fields. Your changes, including unpinning all of them, are saved.
  **Other fields** previews values outside those columns. Open a row for the full record.
- Drag column dividers to resize them. **Row height** switches between compact,
  standard and comfortable spacing. Hover over the pane and refresh buttons for shortcuts.
- **Show deleted** includes soft-deleted rows. Look for **Deleted** under the record key.
  A hard delete removes the record permanently.
- **Model** shows the definition behind the selected records. **Aggregate** calculates
  [summaries](#summarize-records). Use the refresh button to reload the scan and catalog counts.

In narrow windows the catalog and inspector share the same space. Widen the window
to restore your previous pane layout. After a filter or time change, a line on the
left marks the open record if it is still in the grid. If it is outside the loaded
results, the inspector shows a notice.

## Filter records

In the tutorial's **Person** model, choose **Filter** and stay on **Builder**.
Choose `lastName` in **Field**, leave the operator on **Equals** and enter `Lee`.
Choose **Add condition** and set `firstName` to **Equals** `Jane`. Select **Match All**.

[![The Person filter with Match All selected. The two rows match lastName to Lee and firstName to Jane.](../../website/public/images/person-filter.png)](../../website/public/images/person-filter.png)

Switch to **Raw** to see the equivalent Maryk YAML.

```yaml
!And
- !Equals { lastName: Lee }
- !Equals { firstName: Jane }
```

Choose **Apply** to see Jane Lee. Change `Lee` to `Doe` and the current record
no longer matches. Use **Clear filter** to see all rows again. You can also
[run this filter from Kotlin or the CLI](../../core/docs/filters.md#try-the-same-filter-in-three-tools).

- **Match All** requires every condition. **Match Any** requires at least one.
  **Add group** lets you combine the two. For example, match a given last name
  and either of two first names. Parentheses in the results bar show the group.
- **Not** reverses the condition or group beside it. **Range** includes both ends.
  **Value in** accepts comma-separated YAML values. Quote a string containing
  a comma, such as `"Lee, Jane"`.
- Finish or remove incomplete conditions before switching to **Raw**. Filters
  the Builder cannot represent, such as [named search filters](../../core/docs/filters.md#named-search-filters),
  open in **Raw** so you can edit the full expression.

## Summarize records

1. Select **Aggregate** and set the **Record limit**. This tab has its own **Filter**.
   The time travel setting and **Show deleted** still apply.
2. Choose **Add aggregation**, then choose a metric and a compatible field.
   **Stats** gives the count, sum, average, minimum and maximum of an amount.
   Choose a bucket to group the results by date, enum value or type.
3. Choose **Add**, then **Run**. Check the number of matching records above the result.
   **Limit reached** means more records may match. Raise the limit up to 10,000
   or narrow the filter before interpreting the result as a total.

**Count** counts present values of a field. When the model has a required,
comparable top-level field, **Count records** sets up a count using that field.
See [aggregations in Kotlin](../../core/docs/aggregations.md) for a worked example
and guidance on combining pages.

## Inspect a record and compare revisions

In the inspector, search the **Data** tree for fields or follow a reference to a related
record. The back bar returns you to the original record. **Raw** shows YAML.
Use its magnifying glass to show only matching lines. **Copy complete YAML** copies
the whole record, even during a search. Press **Esc** to clear the search and **Esc**
again to close it.

**History** shows the available revisions, newest first. Choose **Newest first**
to reverse the order. Click **Compare revisions** beside a revision to see
the changes since the previous one.

The comparison lists edits after **From** up to and including **To**, in
chronological order. Choose **Start of history** to include the first revision.
Use the version numbers to distinguish edits made within the same second.
For a top-level scalar field with a known previous value, the comparison shows
both values, such as `"Doe" → "Lee"`. Nested and collection edits are listed
as operations.

To see all the fields together, choose the clock icon **View store at this
revision** beside a retained revision. The inspector switches to **Data** and
the whole window becomes read-only at that exact version. Choose **Return to
live** when you are done. The clock is available in the live view after any
running SQL statement, transaction or pending commit has finished.

## Add, edit or delete a record

Choose **Edit** on a current, active record or **Add record** above the grid.
Leave **Key** blank to use the model's key definition. For example, Maryk generates
a UUID for the tutorial's **Person** model. A model keyed by `id` uses that field instead.
An explicit key must be Base64 encoded and agree with any key fields.

An asterisk marks required fields. You cannot change a final field once it has a value.
For optional text, deleting all the characters leaves an **Empty string**. Choose the
× beside the field to remove its value entirely. The editor then shows **Not set**.

For a reference, enter a key or choose the magnifying glass to look up a record.
The picker marks the **Current** value and shows a name or title when available.
Search checks the key, display name, summary and selected sort fields. It reads
additional pages as long as you have a search term, so a large model can take time.
Choose a row to put its key in the draft. The information icon lets you check the
referenced record before saving.

Choose **Save** to write to the connected store. If validation fails, choose the
field name beside the error count to jump to the first field that needs attention.
**Cancel** lets you discard unsaved changes.

Right-click a row to copy its key or data, export it or access record actions.
Before deleting, check the key and preview. **Mark deleted** hides the record
from ordinary scans. **Hard delete** followed by **Delete permanently** removes
the record from the store and cannot be undone in the browser.

## Time travel

On a store that retains past versions, choose the cutoff in one of two ways.

- **Time travel** in the toolbar opens at the latest available cutoff. Enter
  a date and time in your system time zone. Typing `14:30` includes the whole
  minute. Typing `14:30:12` includes the whole second. If a local time occurs
  twice, select the UTC offset for the occurrence you want. Close the time bar
  to return to current data.
- **History** in the inspector lets you
  [open an exact revision](#inspect-a-record-and-compare-revisions). Use it to
  separate two changes made in the same second. The version number in the bar
  identifies the cutoff. Choose **Return to live** to leave that revision.

The window is read-only at either cutoff. The grid, inspector, aggregates,
SQL reads and data exports all use the same boundary. Changing the cutoff
clears SQL read results. Run the query again to see the new values.

## Connect to a remote store

For example, run the CLI on the machine that owns the database. Leave this command running.

```bash
maryk --exec "serve rocksdb --dir /path/to/store --host 127.0.0.1 --port 8210"
```

On the same machine, add **Remote** with `http://127.0.0.1:8210`. From another
machine, keep that URL, enable **Use SSH tunnel** and enter the server's SSH host
and credentials. The HTTP URL is interpreted on the SSH host. The app uses a private
Unix socket for forwarding. On platforms without Unix socket support, use a direct
HTTPS endpoint with TLS termination in front of the loopback server.

If the server requires a bearer token, select a single-line token file on the client.
See the [Remote client guide](../../store/remote/docs/client.md#ssh-tunneling) for transport options.

## SQL queries and writes

Choose **SQL** in the toolbar. The header shows the store and the current mode.
The console starts in **Read only**. **Use selected model** loads a query for
up to 100 rows of the model selected in the catalog. If you've written a
different statement, choose **Keep draft** or **Replace SQL**.

### Run a parameterized query

Try this in the tutorial's **People** store.

```sql
SELECT firstName, lastName
FROM Person
WHERE lastName = ?
LIMIT 10
```

1. Choose **Explain** to see how Maryk plans to read the data. The plan shows
   the operations and inputs without running the statement. **Plan text** and
   **Copy plan** give you the text description.
2. Open **Parameters**. Set the first value to `Lee` as **Text**, without quotes.
3. Choose **Run query** or press **Ctrl+Enter** or **⌘+Enter**. You should see Jane Lee.
4. Choose **Store access** for the reported lookup or scan, index when known,
   requests and rows fetched above the results. **Hide details** closes the list.
   See [the difference between a plan and actual reads](../../sql/docs/execution.md#compare-the-plan-with-actual-reads).

[![The SQL console runs the query with Lee as a text parameter. One table scan fetched one row, Jane Lee.](../../website/public/images/person-query.png)](../../website/public/images/person-query.png)

The grid shows column names and types. Use **View value** for a clipped cell or
**Copy TSV** to copy the results with escaped tabs and newlines. Text includes
SQL quotes so you can distinguish `NULL` from the string `'NULL'`.

### Edit the statement and parameters

- Type a prefix or a table alias followed by a dot for suggestions. **Ctrl+Space**
  opens them on demand. Use **Up/Down** to choose, **Tab/Enter** to insert and
  **Escape** to dismiss. Suggestions include collection columns in `UNNEST`.
- **Parameters** provides one typed input per `?` outside strings and comments.
  The console infers types where possible. Use **Text** for encoded keys or
  enum names, **Use empty text** for an empty string and **NULL** for SQL null.
  Editing the SQL clears parameter values.
- The editor accepts up to 65,536 characters. If an edit exceeds this limit,
  the previous statement stays in place. Edit it or choose **Keep current SQL**
  before running it. For syntax errors, click the line and column to jump to the error.

### Read the result

Completion statistics show requests, rows fetched, expression work, buffer use
and the snapshot version when applicable. Editing the statement, parameters or
read options can leave earlier results visible. Look for **Previous execution**.
A query that reads no models, such as `SELECT 1`, has no store access to inspect.

**Snapshot** uses a retained-history snapshot when the connected store supports it.
**Include deleted** includes soft-deleted rows. **Time travel** applies the grid's
cutoff to SQL reads, even when the store supports a historical cutoff without
an automatic snapshot provider.

The console limits queries to 10,000 rows, 4 MiB of SQL intermediate data, a
separate 4 MiB of displayed results and 30 seconds. **Cancel** or closing the
console stops the current execution. A failure or cancellation can leave
partial results. The console keeps the draft and results for reopening.
Disconnecting clears the connection's results.

### Write and resolve transactions

Turn on **Enable writes** to run `INSERT`, `UPDATE`, `DELETE`, `UNDELETE` or
`DELETE HARD`. Updates and deletes require `WHERE` and accept bounded predicates.
Turn off time travel before writing. Enabling writes turns off snapshot and
include-deleted reads. Committed changes refresh the grid and model counts.

Outside an explicit transaction, each statement uses a serializable autocommit
transaction with version guards. Multi-row writes publish all changes together.
`RETURNING` rows appear in the results. Cancelling before commit discards staging.
After submission, an uncertain outcome requires **Resolve commit** before retrying.
The toolbar still shows **SQL · Resolve commit** when the console is closed.

For explicit transactions, use `BEGIN`, `COMMIT`, `ROLLBACK`, `SAVEPOINT`,
`ROLLBACK TO` and `RELEASE` in write mode. With **SQL · In transaction** visible,
switch off **Enable writes** to read staged changes in the same SQL session.
The browser grid shows committed data. Closing the console keeps the session open.
Disconnecting rolls back staged changes. Finish or resolve pending writes before
changing stores.

See the [query reference](../../sql/docs/queries.md) for supported syntax
and the [write reference](../../sql/docs/writes.md) for mutations and conflict handling.

## Manage migrations

Open **Operations → Migrations** to inspect migration status and metrics. The available
controls depend on the store and your permissions. Refresh the status after pausing,
resuming or cancelling a migration.

## Import / export

Choose the command based on what you want to move.

| What you need | Where to start | What you get |
|---|---|---|
| Model definitions | Right-click a model in **Catalog** and choose **Export model** or use **File → Export all models** | A schema in JSON, YAML, Proto or Kotlin. No records. |
| One record | Right-click the row and choose **Export row**, or choose **Export record** in the inspector | The record identified by the displayed key, optionally with its retained history. |
| One model | Right-click the model and choose **Export model data** | A file containing the model's records, regardless of grid filters. |
| Data for all models | Choose **File → Export data → All data** | One data file per model, including empty models. |
| Database recovery or changes spanning several models | See [Backup and restore](../../store/shared/docs/backup-restore.md) | Engine recovery options and portable state or history backups. |

### Export records

1. Choose **JSON**, **YAML** or **Proto**. The first two formats are readable as text.
2. For a model or the whole store, the default export includes active records.
   Select **Include version history** to keep earlier revisions, soft deletions and
   retained replication revisions with no field changes. To import a soft-deleted
   record, you need its history.
3. Choose a destination folder. A single record or model produces one file in
   that folder. Each data filename includes a stable suffix to distinguish model
   names on case-insensitive filesystems. For an all-model export, read the
   revision ID in `.maryk-export/current` and open
   `.maryk-export/revisions/<revision-id>/` inside the chosen folder.

**Time travel** applies the selected cutoff to every data export. Correct an invalid
date or time before exporting. A history export needs a cutoff or a snapshot version
from the store. A live export of current values can instead use the store's transaction
revision to detect changes.

For model and all-data exports, a changed transaction revision during live capture
requires a retry. At a fixed cutoff or without a transaction revision, the app
rechecks record identities and exported contents. A failed check leaves the previous
export in place. Cancellation has the same effect if the app receives it before
replacing the file or switching the revision pointer.
Single-file exports flush the complete temporary file before replacement and
request a directory sync afterward. Crash durability still depends on the
destination filesystem's rename and directory-sync support.

**Export all models** writes a standalone `maryk_models.json` or `maryk_models.yaml`
bundle when you choose those formats. The Kotlin export includes dependent
declarations so the files can compile together.

### Review and import a file

1. Open the **destination** store and exit time travel. Choose **File → Import data**.
   Select one Maryk data export of up to 64 MiB. The app expects the record keys and
   metadata from the export. An arbitrary JSON array or a schema file will not work.
2. Check the store name and **Destination model**. A recognized filename suggests
   a model. Select another one to check the file against that model instead.
3. Review the record count and, for history, the number of revisions. For a
   file inside a managed export, the review shows the revision whose checksum
   matched. The app imports the bytes it checked. Cancel and reopen the file to
   pick up changes you made on disk.
4. Choose **Import** to add records with their original keys, or **Import history**
   to replay the revisions. Check the result before retrying. Existing keys can be
   rejected while other records in the same file are added.

[![Reviewing an import into the empty Book model in Reading Room. The export contains 13 records and 14 revisions.](../../website/public/images/review-import.png)](../../website/public/images/review-import.png)

In this example, the file includes one soft-deleted book. After import the grid
shows 12 active books. Choose **Show deleted** to include the thirteenth.

The app rejects unknown fields before writing. Protobuf exports describe their
schema, scope and history mode, even for empty models. The destination must match
the schema exactly. Re-export nonempty legacy Protobuf files from their original store.
Current-row imports check all required values and key properties before the first
write. Conflicts with records already in the destination can still reject individual
rows after earlier batches have committed.
An empty YAML model export contains `[]`. A blank or comment-only file is not an
empty export and cannot be imported.
JSON and YAML data files contain record values but no source schema identity.
Before importing one into a changed model, compare the original definition with
the destination. Use a portable state archive for a recovery copy that carries
the source definitions.

Open a managed export file in its original `.maryk-export/revisions/<revision-id>/`
directory. The app checks that file against the SHA-256 entry in the same
revision's `manifest.sha256`, even if `current` now points elsewhere. If the
manifest is missing, incomplete or larger than 64 MiB, or the file fails
the check, import stops before any write. Choose an intact copy of the
revision. The check covers only the selected file. It cannot establish who
produced the export. A standalone copy outside the revision directory has
no embedded checksum, so a changed value that still parses can go unnoticed.

History imports need an empty model in a store that retains all versions and supports
atomic version restore. Each record must start with its creation revision. The app
replays the file in source-version order. A file covers one model. For changes that
must remain atomic across models, use a [portable history backup](../../store/shared/docs/history-backups.md).
Models with incrementing maps also need a portable history backup to retain IDs
allocated and removed in the same revision.

## Shortcuts

| Shortcut | Action |
| --- | --- |
| Cmd/Ctrl+R | reload scan and model counts. |
| Cmd/Ctrl+F | search saved connections in Stores when available, or model names in the browser. |
| Cmd/Ctrl+B | toggle catalog. |
| Cmd/Ctrl+I | toggle inspector. |
| Cmd/Ctrl+A, then Cmd/Ctrl+C | select and copy the focused text block in the inspector. In Raw, this copies only the visible search results. |
| Esc | clear the current search, text or grid selection, dismiss a dialog or hide an open pane, depending on focus. |
| Tab / Shift+Tab | enter or leave the rows in one step. |
| Up / Down | open the previous or next row. Hold Shift to extend a selection. |
| Page Up / Page Down | move by the number of fully visible rows. |
| Home / End | open the first or last loaded row. Reaching the end can load another page. |
| Left/Right on a focused divider | resize a pane or table column. |
| Enter / Space | open the focused record in the inspector. |
| Cmd/Ctrl+click | multi-select. |
| Shift+click | range select. |

## Troubleshooting

| Symptom | What to check |
| --- | --- |
| RocksDB is in use | Close the other window, CLI session or program using the directory. Choose **Retry connection**. |
| No Maryk models found | Choose **Edit store** and point to the existing database directory. Opening a missing path will not create a database. |
| FoundationDB connect fails | Check `libfdb_c` and the cluster file. |
| Remote connect fails | Verify CLI `serve` is running. Check URL, port and tunnel target. |
| No matching records | Check the selected model and time. Choose **Edit filter** to change the conditions or **Clear filter** to remove them. |

## Local state paths

| Local state | Location |
| --- | --- |
| Store configs | `~/.maryk/app/stores.conf`. |
| Pinned columns | `~/.maryk/app/column-pins.json`. |
| Pane visibility, row height, last model and results tab | Java Preferences node `io.maryk.app.ui`. |


## Run from source

The Gradle build uses a JDK 21 toolchain. From the repository root, run

```bash
./gradlew :app:run
```

## First launch of unsigned packages

Some macOS and Windows packages are unsigned. Verify you downloaded the intended
package from the official release page before opening it. If macOS blocks an
unsigned package, look under **System Settings → Privacy & Security** after the
first launch attempt. Windows may also display a security warning.
