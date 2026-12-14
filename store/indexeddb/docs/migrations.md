# IndexedDB migrations

On open, stored model definitions are compared with the configured models.
Compatible changes are handled automatically; incompatible changes require a
migration handler. A `Partial` outcome persists progress and pauses opening;
reopen with the same target to resume through `MigrationContext.previousState`.
Version-update callbacks run after required index backfills and can query them.

A model name stays bound to its stored numeric ID, including when an opening
configuration omits that ID. Reconcile a database with duplicate bindings before
reopening it. An initial version-update callback records the intended schema
before it can write. Resume an interrupted initialization with the original
schema and callback. Existing rows without a published schema or an initialization
identity require recovery with the original writing definition or a known backup.

Opening checks the legacy model summary before storage conversion or migration
callbacks. Duplicate numeric IDs and invalid UTF-8 stop opening and leave the
summary intact. Recover the original metadata from a verified copy before
retrying. The order of duplicate entries cannot establish which one is correct.

## Opening an older store

Read the [storage upgrade guide](../../shared/docs/storage-format-upgrades.md)
before opening a released store. Engine-specific collection and incrementing-map
recovery requirements are in the [storage layout](./storage.md#incrementing-map-lifetime-metadata-and-opening-recovery).

If an opening configuration omits a stored model, the upgrade records its
remaining deletion and change-log work. Opening that model later finishes the
work with its stored schema before application migration callbacks run.

## Pending migrations and other browser contexts

Target-schema matching and unfinished-checkpoint recovery follow the
[shared migration contract](../../shared/docs/migrations.md#target-identity-and-recovery).

Existing browser contexts reject both reads and writes after a pending migration
or schema change. Read responses are checked again before publication, and stale
live listeners stop before decoding another schema's journal entries.

Startup reserves all new model identities and pins compatible upgrade targets
before application callbacks run. A handler can seed another new model without
orphaning its schema on interruption. Reopen with the original definitions and
handler to resume initialization. Models that require a migration must reach
their own migration step before another callback can access them.
