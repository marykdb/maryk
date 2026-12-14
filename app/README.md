# Maryk App (Desktop)

Use the [desktop browser](docs/README.md) to open an existing RocksDB directory,
a FoundationDB directory or a remote Maryk endpoint. The app is built with Compose
Multiplatform.

## What you can do

- Search saved connections, browse the model catalog and inspect schemas.
- Filter and sort records, pin columns, adjust row height and calculate aggregates.
- Inspect typed fields, follow references, copy YAML and compare retained revisions.
  [View the store at an exact revision](docs/README.md#time-travel) to see the
  grid, inspector and SQL results as they were at the time.
- Edit records with validation or use [the SQL console](docs/README.md#sql-queries-and-writes)
  for parameterized queries, transactions, savepoints and commit resolution.
- Export schemas, review an import before writing, export data and monitor migrations.

## Run

From repo root:

```bash
./gradlew :app:run
```

Notes:

- FoundationDB needs `libfdb_c` (see [FoundationDB setup](../store/foundationdb/README.md)).
- Saved store configs: `~/.maryk/app/stores.conf`.

## Full guide

The [app guide](docs/README.md) covers connection settings, browsing, SQL and recovery.
See [In Practice](https://maryk.io/in-practice/) for a walkthrough of the same record in the browser and CLI.

![The browser shows Jane Lee and both revisions of the Person record.](../website/public/images/record-history.webp)

## Application icon

Window, Dock/taskbar, and native installer icons are generated from the original
raster logo on a padded gradient background. Resource processing and packaging
run the generation task automatically. See [brand sources and generation](../branding/README.md).
