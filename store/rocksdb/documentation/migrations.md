# RocksDB Migrations

This guide documents migration behavior in `RocksDBDataStore` and how to operate it safely.

Pass migration settings as `migrationConfiguration = MigrationConfiguration(...)`.
Use `versionUpdateHandler` for post-migration work.

## Opening existing stores

Opening compares stored and configured model definitions. Compatible changes are
handled automatically; incompatible changes require the migration hooks below.
Startup rejects incomplete model metadata, duplicate IDs, and model names bound
to more than one ID before using the inventory.

Before running startup callbacks, RocksDB reserves the schemas of new and
compatible models that those callbacks can write to. A callback can therefore
write to a later model whose definition is still pending. If startup is
interrupted, resume with the original IDs and target schemas. A new model
whose initializer is pending also needs its version-update handler. If an
older interrupted seed recorded only its schema digest, finish that seed
before registering another new model.

Opening can upgrade the supported released layout before application schema
migrations. Stop old writers, retain a recoverable source copy, and follow the
[storage upgrade guide](../../shared/docs/storage-format-upgrades.md).

If a historical index query misses rows after rebuilding or retiring another
index, reopen the store with history enabled and run `verifySecondaryIndexes`
for that model. Older index cleanup could remove historical entries from a
neighboring index. When the primary history is intact, `repairSecondaryIndexes`
can reconstruct those entries. Run verification again to confirm the repair.

Older stores receive a one-time version-watermark repair by scanning current
rows and replication tombstones per model. The scan uses constant memory, but
startup time depends on stored data size. A completion marker skips the repair
on later opens. Watermarks committed with atomic requests and transactions then
keep snapshots current after reopen.

## When migration is required

Follow the [shared migration contract](../../shared/docs/migrations.md) for schema
compatibility, hook outcomes and target recovery.

## Handler contract

Hooks receive `MigrationContext<RocksDBDataStore>` and return `MigrationOutcome`.
See [phases and outcomes](../../shared/docs/migrations.md#phases-and-outcomes) for hook ordering.

## Runtime phases

Expand, Backfill, Verify and Contract run in order, with persisted progress.
See [phases and outcomes](../../shared/docs/migrations.md#phases-and-outcomes) and
[target identity](../../shared/docs/migrations.md#target-identity-and-recovery).

## Dependency ordering and cycles

Migrations are executed in dependency order across models.
- A model migrates after models it references, including their index backfill,
  version-update hook writes, and schema metadata publication. Dependent backfills
  therefore read the finalized dependency data.
- Cycles are rejected before execution with `MigrationException`.

Dependent migrations read finalized schema and index state from their dependencies.

## Released storage recovery limits

The unversioned released layout upgrades directly to storage format 2. The upgrade inventories collection storage even when
a model has no floating-point properties. Ordinary empty counts remain `[0]`.
An old retained current `[0]` can also mean deletion: its original creation version
proves an empty collection present, while an exact-version historic empty payload
proves deletion. Other current zeros require authoritative recovery. The upgrade
stops during Expand, before moving source rows, and reports the model, qualifier
and version rather than guessing from aggregate counts.

Incrementing maps require their maximum allocated key over the record's complete
lifetime, including removed map instances and removed ancestors. Current keys
cannot prove that maximum after a replacement or removal. Creation-only records
need no historic recovery. Edited records require continuous retained history or
an externally verified recovery of every allocation maximum. Recovery scans raw
historic qualifiers without interpreting ambiguous value payloads and persists
maxima before Backfill. Interrupted scans only increase the recovered maxima.

Retained history must have been enabled continuously and must not have been
pruned. Matching the creation marker and latest frontier validates the retained
bounds; it cannot prove that no intermediate interval was erased. If history was
disabled or pruned, recover from an authoritative application log or backup.
Without sufficient evidence, opening fails with the model and record identity;
it does not silently reuse a possibly erased allocation key.

Allocation maxima use the model metadata family under
`maryk.incmap/<modelId>/` followed by the scoped record key and canonical map
qualifier. `maryk.incmap.verified/<modelId>/` records a complete per-record recovery
attestation. Writing an attestation alone does not recover missing maxima; it is
valid only after the complete lifetime has been established. Hard deletion clears
both kinds of metadata. Older intermediate development checkpoints that predate
these proof rules are rejected; they are not a released compatibility baseline.
Application migrations that change record identities, incrementing-map qualifiers
or key definitions must remap these lifetime watermarks with the corresponding
data. A storage-format opening does not perform an application schema migration.

## Startup handoff to background

Use:
- `migrationConfiguration.migrationStartupBudgetMs`
- `migrationConfiguration.continueMigrationsInBackground = true`

Behavior:
- If budget is exceeded, migration continues in background.
- Requests to pending models are rejected until completion. This includes queries
  that follow record references into a pending model. Queries that only read
  ready models can continue during migration.

## Operator control API

Use the [shared operator API](../../shared/docs/migrations.md#operator-controls)
for status, waiting, pause, resume and cancellation. A canceled store instance
must reopen to resume the persisted migration.

## Lease behavior

Default lease is `RocksDBLocalMigrationLease`.
- Prevents duplicate runners in-process.
- Cross-process migration lease is usually unnecessary because RocksDB lock already enforces a single opener.

You can inject `migrationLease` for custom orchestration.

## Observability

Retry controls:
- `migrationConfiguration.migrationRetryPolicy.maxAttempts`
- `migrationConfiguration.migrationRetryPolicy.maxRetryOutcomes`

Status payload includes:
- runtime state
- current phase
- attempt
- last error
- cursor presence
- retry count
- ETA estimate

Metrics:
- `migrationMetrics(modelId)` / `migrationMetrics()`

Audit events:
- default: emitted to `migrationConfiguration.migrationAuditEventReporter` (default reporter logs line output)
- optional persistence: set `migrationConfiguration.persistMigrationAuditEvents = true`
- read persisted history: `migrationAuditEvents(modelId, limit)`

## Recommended rollout pattern

1. Deploy with `migrationConfiguration.continueMigrationsInBackground = true`.
2. Set conservative retry policy.
3. Watch `migrationStatuses()` and `migrationMetrics()`.
4. Use `pause/resume/cancel` only for operator interventions.
5. Enable persisted audit events only when durable per-model history is required.

## Minimal four-phase example

```kotlin
RocksDBDataStore.open(
    keepAllVersions = true,
    relativePath = "path/to/store",
    dataModelsById = mapOf(1u to Account),
    migrationConfiguration = MigrationConfiguration(
        migrationExpandHandler = { context ->
            // Prepare compatibility before data rewrite
            MigrationOutcome.Success
        },
        migrationHandler = { context ->
            // Backfill existing rows
            MigrationOutcome.Success
        },
        migrationVerifyHandler = { context ->
            // Validate rewritten data
            MigrationOutcome.Success
        },
        migrationContractHandler = { context ->
            // Final cleanup after verification
            MigrationOutcome.Success
        }
    )
)
```

Migration request access belongs to the callback's store instance. Calling another
RocksDB store from a callback does not bypass that store's pending migration guard.
