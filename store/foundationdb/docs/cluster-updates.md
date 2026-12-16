# Cluster-wide live updates

By default, `executeFlow` only receives updates originating from the current process (in-memory update flow).

Enable the cluster update log to propagate updates between multiple processes connected to the same FoundationDB cluster + `directoryPath`:

```kotlin
val store = FoundationDBDataStore.open(
    directoryPath = listOf("maryk", "app"),
    dataModelsById = mapOf(1u to Account),
    clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
        enableClusterUpdateLog = true,
        clusterUpdateLogConsumerId = "node-1",
    ),
)
```

Enable the log on every writer whose commits these subscriptions must observe.

Typical use cases:
- Multiple app nodes serving realtime subscriptions: any node write becomes visible to listeners on all nodes.
- Read/write split: API nodes listen for updates while worker nodes write in background.
- Service decomposition: independent services share one Maryk store root but still receive consistent update events.
- Short catch-up after restart/outage: consumer cursor resumes inside retention window.

Notes:
- Models containing sensitive properties cannot use the cluster update log. Startup rejects this combination rather than persisting logical update payloads in plaintext.
- Uses FDB itself (append-only, sharded) and writes the log entry in the same transaction as the data mutation.
- The tailer delivers local and peer writes in native commit order within
  each shard. All writes to a record use the same shard. With cluster
  logging enabled, local notifications also wait for that journal delivery.
  A new tail cursor starts from retained entries and checks the pruning
  marker for unread gaps. Live subscriptions use their native snapshot
  version to discard covered entries, even when an entry's source revision
  predates the tailer's first read.
- If an update in the reader's scope is unreadable, active listeners receive a
  storage error. The reader preserves the last complete batch cursor so it can
  retry within the retention window. This covers inline updates as well as
  updates stored in multiple chunks.
- A tail read stops at the configured entry count or 3,000,000 bytes of
  encoded update payloads, whichever comes first. Chunked updates count at
  their reconstructed size. The next read resumes at the first deferred
  entry. This byte limit applies before decoding and excludes object overhead.
- State imports preserve both the archived creation revision and the current
  record revision. When those revisions differ, upgrade all cluster-log
  consumers before importing state so peers can read the restored additions.
- Retention is time-based. For newly replayed historical updates, retention runs
  from their arrival while delivered events still carry the original revision.
  Upgrade every reader and writer to use this delivery window. Older entries
  without arrival metadata retain their original retention behavior.
  Pruning records the greatest removed log key per model, shard, and log
  region in the same transaction as deletion. If a consumer falls behind
  that key, affected active and opening subscriptions receive a storage error
  and must reopen to obtain a fresh snapshot. The tailer then resumes from
  the recorded key. Subscriptions that do not query or reference the affected
  model stay active. Remove old pruning binaries during the coordinated
  upgrade so every subsequent prune participates in gap detection.
- The durable store clock uses 64 shared `__updates__/v1/hlc_max/<shard>`
  buckets regardless of the configured journal shard count. Each mutation
  updates one bucket with atomic `BYTE_MAX` even if logging is disabled.
  A committed transaction receipt also persists its reported revision, including
  any space occupied by reads that followed its final write.
  Each node refreshes the maximum in the background. It watches journal heads
  when logging is enabled and also periodically reads the shared clock so it
  can observe writers with logging disabled.
- `clusterUpdateLogConfiguration.clusterUpdateLogConsumerId` should be stable per node/process across restarts. Changing it creates a fresh cursor and can duplicate delivery for up to the retention window.
- Log keys include `modelId` early, so consumers can range-scan only the models they care about.
- Upgrading from the legacy HLC-ordered cluster log to the commit-ordered log is a coordinated operation: stop or quiesce every reader and writer, upgrade all binaries, then restart them. Consumers drain persisted legacy entries before storing a one-way commit-ordered cursor. Do not run mixed old/new binaries or roll back after that cursor is stored; old binaries cannot enforce or understand the transition.

Observability:
- `FoundationDBDataStore.getClusterUpdateLogStats()` exposes tail/GC counters, HLC sync counters/backoff, last activity timestamps, observed cluster HLC, and active listener counts per model.
- Use it to detect stalled tailers (`lastDecodedAtUnixMs` / `lastTailAtUnixMs`), error spikes (`tailErrors` / `gcErrors`), or unnecessary tail load (`tailTransactions` growth).

## Configuration reference

All options below belong to `clusterUpdateLogConfiguration`.

| Configuration | Behavior |
| --- | --- |
| `enableClusterUpdateLog` | Persist each local write (add/change/delete) into an FDB-backed update log and tail that log back into this process to drive `executeFlow` listeners across a whole cluster (multi-writer, multi-reader). It cannot be enabled when a registered model contains sensitive properties because cluster-log payload encryption is not yet supported. |
| `clusterUpdateLogConsumerId` | Required when cluster update logging is enabled. Must be unique per node/process (cursor stored under `__updates__/v1/consumers/<id>`). |
| `clusterUpdateLogOriginId` | Optional. Defaults to the consumer ID. Both IDs must be valid Unicode. The effective origin must fit in 65,535 UTF-8 bytes. |
| `clusterUpdateLogShardCount` | Number of log shards (per store root). Higher spreads write hot-spotting; tailers read per-shard cursors. The first enabled open persists this value; later opens must match it. Changing it requires an explicit offline log migration so backlog and retention GC remain reachable. |
| `clusterUpdateLogRetention` | Time window to keep log entries (default 1 hour). A background job clears old ranges by timestamp. |
