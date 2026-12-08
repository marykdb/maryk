# Remote clients and recovery

See the [Remote Store overview](../README.md) for a first connection.

```kotlin
val remote = RemoteDataStore.connect(
    RemoteStoreConfig(
        baseUrl = "https://store.example.test",
        bearerToken = System.getenv("MARYK_BEARER_TOKEN"),
        flowRetryPolicy = RemoteFlowRetryPolicy.Default,
    )
)
```

Notes:
- `RemoteDataStore.connect` is `suspend`; call it from a coroutine.
- HTTP and HTTPS are supported. A bearer token over public plain HTTP is rejected by default before network I/O. Loopback HTTP and SSH tunnel connections remain allowed; passing `allowInsecureBearerTransport = true` to the two-argument `RemoteDataStore.connect` overload is the deliberate unsafe opt-in for a public plaintext connection.
- `baseUrl` must not contain query params, fragments, user info, or leading/trailing whitespace.
- For direct internet exposure, terminate TLS in a reverse proxy and forward to the loopback server.
- Flow reconnect is opt-in to preserve legacy completion behavior. `Default` retries
  five times with bounded exponential backoff. A retry can repeat opening data.
- After a server restart, read-only batches and flows with reconnect enabled can
  refresh their route binding when the server advertises the same definitions
  and capabilities. Any datastore identity advertised on connection must still
  match. Create a fresh client for writes, restores, or a switch to another store.
- A `ScanUpdates` flow rebuilds the view on automatic reconnect after its first
  ordered header. Apply the retry's empty `InitialValuesUpdate` before the
  following snapshot rows. The query checkpoint stays at or above the previous
  opening's checkpoint. If the original request omitted `orderedKeys`, this
  rebuild requires a server that advertises flow gap support. An older peer
  ends the interrupted flow with `UpdateStreamGapException` so the caller can
  open a fresh subscription. The stream also reports a gap when a secondary
  index resolves `startKey` from a record. The opening index position is
  local to that connection and can change if the record moves or disappears.
  A primary-key start can still be retried. This includes primary-key-ordered
  scans using a fully equality-bound index when both connections support the
  key-derived boundary.
- A `GetUpdates` flow also preserves its previous opening checkpoint on
  automatic reconnect. Its reset and snapshot rows rebuild the point cache
  while retaining each row's record revision. The reconnect count resets
  after the complete opening arrives. Repeated incomplete openings can
  exhaust the configured retry limit and end collection with a disconnect error.
- Set `heartbeatTimeoutMillis` when the client must reconnect stalled connections.
  Protocol-v2 clients negotiate server heartbeat frames; legacy clients never
  receive them.
- If an upgraded server reports a backend subscription gap or its listener
  queue overflows, the flow fails with `UpdateStreamGapException`. Automatic
  transport retries stop. Open a fresh subscription snapshot before applying
  more live updates.

If you supply your own `RemoteStoreConfig.httpClient`, close it when you're done
and configure it to avoid automatically replaying writes. A lost response can
hide a committed write.

Use it like any other store. This example assumes that the server registers the
[Person model](../../../core/docs/datamodel.md) and the client uses the same definition:

```kotlin
import maryk.core.query.requests.scan

val people = remote.execute(Person.scan(limit = 20u))
```

Stores with managed migrations also expose the shared `MigrationAdmin` API through
the remote client. The desktop Operations → Migrations dialog uses the same
endpoint; when the App connection has a bearer-token file configured, that token
is sent with the administration request. Authorization callbacks receive one of
`MigrationStatus`, `MigrationPause`, `MigrationResume`, or `MigrationCancel`, plus
the target model name for control operations. The CLI currently manages migrations
only on its directly connected local RocksDB or FoundationDB store; it does not
connect to Remote Store endpoints.

Execute several ordered requests in one round trip:

```kotlin
val responses = remote.execute(
    Requests(
        Person.add(firstValues),
        Person.add(secondValues),
    )
)
```

`Requests.create(context = ...)` also supports Collect & Inject batches containing
unresolved `Inject` values. Responses preserve request order. Execution is fail-fast
and is not transactionally atomic.
Remote rejects batches that contain both a mutation and a dependency that has
yet to resolve. When a dependent read fails after earlier requests completed,
`RemoteBatchOutcomeUnknownException.completedRequestCount` reports that prefix.

The `/info` response advertises atomic limit metadata whenever atomic requests
are supported. Remote exposes it through `atomicCapabilities` and rejects count
limits before sending the request. Advertising atomic support without its limits
is invalid and prevents connection. Structured backend limit failures survive
transport.

An explicit `AtomicRequest` is transported as one batch member. The `/info`
response advertises the backend's `supportsAtomicRequests` capability (absent
means false for older servers). All participating models and semantic mutation
permissions are checked before execution, including guards and soft-delete
changes. The atomic request is forwarded once; Remote never decomposes it into
ordinary requests. An outer `Requests` batch still has its existing sequential
semantics. Retain the original atomic request and its ID when retrying an uncertain
network outcome.

## SSH tunneling

Remote store supports SSH forwarding through a private Unix-domain socket via the system `ssh` binary.
Provide an SSH config and the client will open the socket before connecting.

```kotlin
val remote = RemoteDataStore.connect(
    RemoteStoreConfig(
        baseUrl = "http://remote-host:8210",
        ssh = RemoteSshConfig(
            host = "remote-host",
            user = "maryk",
            remotePort = 8210,
            identityFile = "~/.ssh/id_ed25519",
        )
    )
)
```

Notes:
- `remotePort`/`remoteHost` default to the `baseUrl` host/port if omitted.
- The built-in factory creates an owner-only directory under `/tmp` and forwards through its Unix socket. `localPort` is retained for direct callers of the legacy tunnel factory and is ignored by `RemoteDataStore.connect`.
- The SSH HTTP client requires the private socket and disables redirects. Custom SSH factories must implement `SshUnixSocketTunnelFactory`. An injected HTTP client cannot be used with SSH. Platforms without POSIX Unix sockets reject this connection mode; use HTTPS there.
- OpenSSH uses `ExitOnForwardFailure` and reserves `LocalCommand` to confirm that it has bound the socket before the client sends HTTP requests.
- An SSH tunnel can safely connect to a loopback-bound server without bearer authentication.

## Update history

The client transports `getUpdateHistory` and `scanUpdateHistory`, including
their continuation cursors. The server must support these requests and its
backing store must retain values and a ready update-history index. An older
server does not gain the new request type through a client upgrade. See
[history paging](../../../core/docs/query.md#getscan-update-history).

## State backup and restore

Use the shared `backupState` / `restoreState` APIs on `RemoteDataStore`; check
`remote.supportsStateBackup` first. Both peers and the backing store must support
it. Export uses one server-owned capture and inherits the backing store's limits.
Reconnect after a server restart to refresh the state schema binding before
starting a backup or restore.
Follow the [state backup guide](../../shared/docs/state-backups.md) for storage
adapters, target settings and restore steps.

State restore and default history restore (`requireEmpty = true`) also require
`remote.supportsRestoreTargetEmptiness`. The server verifies that every declared
model is empty, including primary evidence that a scan might miss, before the
client reads the archive. This check uses the model's `Scan` permission.

Closing the remote store cancels its state operations without closing an
application-supplied HTTP client. On export failure, the SDK also attempts an
explicit server cancellation for up to five seconds. Cleanup is best effort if
the network is unavailable. There is no automatic reconnect or archive resume.

State restore applies atomic batches, not one whole-archive transaction. A lost
acknowledgement can follow a committed batch: discard the isolated target and
restart rather than retrying that batch blindly. The server requires `StateBackup`
for export, and `StateRestore` plus applicable `ProcessUpdate` permissions for import.

See [protocol details](protocol.md#state-archive-transport) for framing, idle
bounds, admission and cancellation behavior.

## Atomic backup restore

History backup and restore for models with incrementing maps require the
server's versioned allocation capability. Export checks `GetChanges`
authorization for the model. Restore requires `Change` authorization when a
revision carries allocation metadata.

For retained history, both peers and the backing store must support atomic
source-version replay. The client negotiates that capability and sends each group
to `/v1/restore-version` with the schema binding. Reconnect after a server
restart before starting or resuming a restore or replication session.
Authorization checks cover every affected model and the group's
`ProcessUpdate` operations before replay. The group commits atomically and
preserves original versions.

For a merge (`requireEmpty = false`), the client checks archived keys that the
directory lookup omitted before submitting any version groups. This requires a
server that advertises restore target verification. An older server can still
merge an archive whose keys all resolve in the record directory. Verification
checks `Get` and `ProcessUpdate` with `Add` authorization for the model.
When the merge introduces or extends unique ownership, the client also reads
the target's retained ownership history, including hard-deleted lifetimes on
stores that retain them. This uses `Scan`, `Get` and `GetChanges` on the
affected models before sending any restore groups. A client requires a server
that advertises whether it retains hard-deleted lifetimes for this check.

Follow the [history backup guide](../../shared/docs/history-backups.md) for source
and target settings. A lost response can have a committed outcome; use an isolated,
disposable target and publish it only after complete restore and validation.

## Serializable transaction scopes

Remote carries normalized transaction journals through the same request protocol and reports the backend transaction capabilities through `/info`. The server authorizes every read and mutation in the journal before executing it. Unauthorized commit resolution reports an uncertain outcome because authorization failure cannot establish whether an earlier attempt committed. No server-side native transaction is held between RPC calls.

The [shared contract](../../../core/docs/query.md#serializable-transactions) describes
read-your-own-writes, savepoints, conservative revision conflicts, deadlines and
commit resolution.

If a commit is uncertain, call `resolveCommit()` on the same transaction. The
client can retry the exact commit on its original server binding. After a restart,
it can look up the receipt without applying writes if the advertised schema,
capabilities, and store identity still match. The lookup confirms only receipts
from the server generation that accepted the commit.

A physical backup can confirm the commit when it contains that receipt and the
same store identity. If the receipt is missing, the outcome remains uncertain.
