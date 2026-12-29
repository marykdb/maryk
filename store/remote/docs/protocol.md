# Remote HTTP protocol

This reference describes how a Maryk client and server exchange requests,
stream changes and transfer backups over HTTP. For a first connection, see
the [Remote Store overview](../README.md).

Structured request/response payloads use Maryk ProtoBuf. Snapshot versions and
state archive transport use the binary forms described below.
For application backup steps, use the [state](../../shared/docs/state-backups.md)
or [history](../../shared/docs/history-backups.md) guide.

## Request limits and authorization

- `Authorization: Bearer <token>` on every endpoint when server authentication is configured.
- Ordinary `POST` endpoints use `application/x-maryk-protobuf`.
  State restore uses `application/x-maryk-state-backup-v2`. Versioned restore
  and replication use `application/x-maryk-schema-bound-update`.
- Empty request bodies are rejected except for the query-parameter-only state cancellation endpoint.
- Ordinary request body max size is 16 MiB; a state restore batch is limited to 5 MiB.
- Execute batches are limited to 256 requests. Query filters are limited to
  1,024 work units and fetches to 128 aggregations.
- Statically resolvable request type, work, and authorization checks are
  preflighted for the full batch before execution. Mutation batches cannot
  depend on an earlier collected result. Execution is not transactional:
  datastore or response-encoding failures can still occur after an earlier
  request has completed.
- Each response frame is limited to 16 MiB; a batched execute response is limited
  to 64 MiB total.
- Flow updates use rendezvous delivery into the response writer, preventing an
  additional application-level queue of updates from growing ahead of a slow client.

## Endpoints

| Endpoint | Contract |
| --- | --- |
| `GET /v1/info` | `RemoteStoreInfo` (definitions + model id map + capabilities) |
| `GET /v1/state-backup?captureId=<uuid>&batchSize=250&maxChunkBytes=1048576` | one consistent state export |
| `POST /v1/state-backup-cancel?captureId=<uuid>` | cancel this caller's capture |
| `POST /v1/state-restore` | one validated state-v2 batch, committed atomically |
| `GET /v1/snapshot-version` | authoritative 8-byte point-in-time read boundary |
| `POST /v1/execute` | `Requests` in. Legacy single-request clients receive one raw ProtoBuf response; clients requesting `X-Maryk-Execute-Protocol: 2` receive length-prefixed response frames and may send batches. |
| `POST /v1/scan-rows` | One schema-bound Scan in. Returns consecutive length-prefixed value pages. |
| `POST /v1/flow` | `Requests` (single fetch) in, stream of length-prefixed `UpdatesResponse` |
| `POST /v1/restore-version` | one complete source-version group, committed atomically |
| `POST /v1/restore-target-absence?model=...` | verify apparent absences before history replay |
| `POST /v1/restore-target-empty?model=...` | verify that a model is empty before default history or state restore |
| `POST /v1/process-update` | `UpdateResponse` in, `ProcessResponse` out |
| `POST /v1/admin/migrations` | versioned migration status/control payloads |

When `supportsRestoreTargetCreation` is advertised, the restore target endpoint
accepts `application/vnd.maryk.restore-creations`. It reads a batch of fixed-width
primary keys followed by their unsigned 64-bit big-endian creation versions in
the same order. It checks the creation versions against retained replication
tombstones. The legacy key-only request continues to use `application/octet-stream`.

`supportsRestoreTargetAbsence` in `/v1/info` advertises the merge verification
endpoint. A request names the model in the query and sends up to 250 concatenated
fixed-width record keys in an `application/octet-stream` body. The server uses
its model's key width, checks `Get` and `ProcessUpdate`/`Add` authorization, and
returns HTTP 409 if it finds surviving record data. A successful read-only check
returns the protobuf acknowledgement `verified = true` (field 1).

`supportsRestoreTargetEmptiness` advertises the server-side emptiness check. It
takes the model name in the query, has no request body, and requires `Scan`
authorization. The backing store checks the directory and its independent
record evidence. A nonempty or inconsistent target returns HTTP 409. A verified
empty model returns the same `verified = true` acknowledgement. Clients perform
this check for each declared model before reading the restore archive.

Retained-history point-in-time export and backup require `GET /v1/snapshot-version`. Upgrade the
Remote client and server together before relying on that guarantee: a newer
client intentionally fails closed when an older server lacks the endpoint rather
than exporting pages from different points in time.

The info response advertises `supportsSnapshotVersion` from the actual backend,
separately from `keepAllVersions`. SQL historical reads require both capabilities.
An older info response without this flag defaults to unsupported; upgrade both
client and server to advertise historical SQL support.

Remote execute protocol changes require a matched client and server deployment.
Upgrade both together before using `X-Maryk-Execute-Protocol: 2` batches or
relying on their framed response contract. Mixed protocol generations are not a
supported batch compatibility target; keep legacy single-request framing only as
a transition aid.

For batch responses up to 16 KiB, the server sends one bounded body and the client decodes frames directly from slices of that body when its length is known. Larger responses and responses without a declared length retain incremental frame decoding. Frame counts, payload bounds, and trailing-byte validation apply to both paths.

The client accumulates large bodies and frames as bytes arrive, transferring channel buffers without an intermediate staging array. Allocations based only on a declared length remain bounded to 16 KiB. Decoding still requires one complete frame in memory.

When a datastore reports a read budget failure on the first execute request,
the HTTP 400 response carries `X-Maryk-Read-Budget-Exceeded: 1`. A history
response that exceeds the wire frame limit before any batch member completes
returns HTTP 413 with the same header. Complete-history readers retry a smaller
page at the same cutoff and check the overlap. A completed-prefix
acknowledgment takes precedence over the read-budget header.

Clients can send `X-Maryk-Ordered-View: 1` on execute requests to allow finite
update responses to share a snapshot row with an identical chronological
addition. The current client sends this header and expands shared rows in the requested order,
including repeated point positions, and gives each decoded row its own mutable
values. Sharing preserves the raw value payload, including floating-point bits.
Clients that omit the header or send an unrecognized version receive the full
ordered view in the expanded field. Responses with no shared rows also use the
expanded representation. Both forms use the same per-frame limit.

The client confirms a commit when every submitted mutation has its corresponding
success statuses in order, including the submitted add keys and any generated
incrementing-map keys. An incomplete acknowledgement yields an unknown outcome.
On the original binding, retry the same transaction or change-set ID with the
same request to recover the recorded result.

After the binding changes, a retained transaction sends its exact commit request
to `POST /v1/transaction-receipt`, using the usual schema-bound execute format.
Send the current binding in `X-Maryk-State-Schema`, the original binding in
`X-Maryk-Receipt-Origin`, and the original `X-Maryk-Receipt-Store` from
`GET /v1/info`. The server authorizes the transaction members and looks up the
receipt without executing the journal. The receipt and its origin are stored
atomically. If no receipt matches the identity, origin, and request, the outcome
remains uncertain.

## State archive transport

`RemoteStoreInfo.supportsStateBackup` is additive boolean field 13 and defaults
to false when absent. It reflects the backing store's state capability. It does
not grant authorization or remove the history-disabled target requirement.

State clients retain the `X-Maryk-State-Schema` binding from `GET /v1/info`
and send it with each state backup or restore request. Backup responses echo
the binding before any archive data. The binding changes when the server
registers its routes again. Reconnect to negotiate current definitions after
a server restart or a binding mismatch. Both ends need to support this
binding for state backup and restore. On the wire, both the stream and
restore batches retain their v2 framing. A client writing a portable backup
with `StateBackupArchiveWriter` includes the negotiated source definitions
in a v3 archive. This requires no Remote protocol upgrade.

For ordinary execute and flow requests, clients that received a binding use
`application/x-maryk-schema-bound-request` and send that binding. The server
checks it before decoding and echoes it on the response. The same binding is
checked and echoed for snapshot versions, history allocation and coverage
reads, and restore target verification. Older servers and clients can still
use the original ordinary request format without a binding.
Schema-bound write and subscription requests reject unknown fields and
duplicate scalar assignments before they can silently change the payload.

Versioned restore and replication also require this binding. Send it with
`POST /v1/restore-version` and `POST /v1/process-update` using
`application/x-maryk-schema-bound-update` for the request. Responses use the
usual protobuf content type. A missing or stale binding fails before payload
decoding. Upgrade both peers for these operations.

`GET /v1/state-backup` requires a fresh UUID `captureId` and accepts `batchSize` (1–1,000) and `maxChunkBytes` (1–1 MiB).
It responds with `application/x-maryk-state-backup-stream`: a four-byte big-endian
length followed by up to 64 KiB of shared archive bytes. A zero length is a
transport heartbeat, emitted roughly once per second during capture waits.
Negative/oversized lengths and truncated frames are rejected. The assembled
archive independently verifies its manifest, chained checksums, completion frame
and EOF. There is no whole-response byte ceiling or automatic resume. The stream
retains a normal call-admission permit until capture and response cleanup end.

Cancellation uses the authenticated, idempotent `POST /v1/state-backup-cancel`
control request with the same UUID. Only the owning principal can cancel an active
capture. Control calls have a separate bounded admission pool so they work when
all normal call slots are occupied. The SDK attempts cancellation for up to five
seconds after a failed/abandoned export, preserving the original error if cleanup
also fails. Capture registration must complete within 30 seconds of the incoming GET; bounded
60-second cancellation markers prevent cancellation-before-registration races.
Clients must not reuse capture UUIDs. Unknown pending cancellations require export
authorization; exhausted registration capacity rejects new captures until it clears.

`POST /v1/state-restore` uses `application/x-maryk-state-backup-v2`. The body is one
complete archive containing exactly one model and one nonempty records chunk,
not the heartbeat-framed export response. Maximum body size is 5 MiB, including
archive framing. Shared limits still apply: at most 1,000 records and 1 MiB of
record/allocation payload, plus backend atomic replay limits. All bytes, checksum
completion and EOF are validated before replay. Success returns the same explicit
protobuf committed acknowledgement as `/v1/restore-version`; missing/invalid
acknowledgements fail, with a potentially committed outcome if transport breaks.

Authorization uses `StateBackup` for all exported models and `StateRestore` plus
applicable `ProcessUpdate` permissions for each imported batch. Denial before
streaming returns 403. Revocation or a backend failure after streaming starts
terminates the response without a successfully validated complete archive.

## Finite map projections and scan prefixes

Send `X-Maryk-Info-Version: 2` with `GET /v1/info` to request
`supportsMapValueGraphs` and `supportsScanPages`. Without that opt-in the
server omits both fields. This preserves the exact bytes that a client using the original binding
compares before recovering a transaction receipt after a server upgrade.
Clients that received neither capability keep that original view when
refreshing a binding. Open a new connection to discover added capabilities.

Absent flags mean unsupported. A client requesting either feature checks
the flag before submitting. The map projection uses graph variant 5 in Get and Scan.

For a single finite Scan without aggregations, `X-Maryk-Scan-Page-V1` carries a
decimal boundary budget from 1 to 1,048,576 bytes. The server applies the normal
authorization and response limits. A successful response echoes the header
with value `1`. Its single ordinary length-prefixed response is followed by a
window flag byte. Zero means no window, one means inclusive and two means
exclusive. A nonzero flag is followed by the length-prefixed opening tuple.
Index scans then carry one length-prefixed ordering tuple per returned row.
Other scans carry none. Clients reject missing or extra metadata. Ordinary
requests and responses retain their existing framing.

## Finite row streams

A server advertising `X-Maryk-Scan-Rows-V1: 1` on `GET /v1/info` accepts a
schema-bound `Requests` body containing one Scan on `POST /v1/scan-rows`.
The server checks Execute permissions for the scan and its referenced models
and renews authorization before writing each page.

The response uses `application/x-maryk-protobuf-stream`. Each frame contains
a four-byte big-endian length and one ordinary `ValuesResponse` of at most
16 MiB. The scan limit bounds rows per page. Byte limits may shorten a page.
A complete response has at least one frame and ends immediately after the
first page without a continuation cursor. Early EOF, trailing frames and
stalled cursors fail collection. The client never replays delivered rows.

Each collection opens a fresh request. The server releases each page's
reader before writing it. A slow collector may have buffered pages in transit.
Stopping collection cancels the HTTP response. Transactions and older peers
continue to fetch individual pages through `/v1/execute`.

## Streaming format

- Each message is `length (4 bytes, big-endian)` + `ProtoBuf payload`.
- Legacy clients reject zero/negative lengths, truncated frames, trailing bytes,
  and frames larger than 16 MiB.
- Clients requesting `X-Maryk-Flow-Protocol: 2` accept zero-length heartbeat frames.
  The payload frame format remains unchanged.
- For a request with `X-Maryk-Flow-Gap: 1`, a server can echo that header
  and signal a backend subscription gap with a terminal signed length of
  `-1` and no payload. This frame ends the flow and requires a fresh snapshot.
- To rebuild a `ScanUpdates` subscription after an interrupted opening or live
  delivery, the client sends the same query with an explicit empty `orderedKeys`.
  The opening is an ordered key header followed by complete rows in that order.
  If the original request omitted `orderedKeys`, the client requires the flow
  gap header echo on the rebuilt stream before applying its opening.
- A secondary-index scan can resolve `startKey` to an index entry using the
  anchor record in its opening snapshot. The wire opening carries result keys
  and their sorting keys. When the scan relies on the anchor record, the
  client reports a gap on interruption after the first ordered header and
  requires a fresh subscription. When a fully equality-bound index derives
  its start directly from the filter and primary key, the client requires a
  flow gap header echo on both connections before using that boundary.

## Remote regular-expression filters

`RegEx` and `MatchesRegEx` accept a bounded subset on the server: at most 256
pattern characters, literal characters, outer `^`/`$` anchors, `.`, flat character
classes, escaped literal punctuation or `\d`, `\D`, `\s`, `\S`, `\w`, `\W`,
`\n`, `\r`, `\t`, `\f`, and at most one `*`, `+`, or `?` repetition of a
consuming character atom. For example, `^garcia.*$` remains supported.

Groups, alternation, counted repeats, backreferences, lookarounds, flags, nested or
intersected classes, and multiple repetitions return HTTP 400 before datastore
execution. The same check applies to nested filters, collected reads, flows, and
mutation batches. This bounds backtracking in full-string matching; local trusted
queries retain the complete regex API. Exact and prefix named search remain
available through `Matches` and `MatchesPrefix`.

## Transport format compatibility

Models with floating-point fields inside packed value objects or NANOS DateTime
properties require matching transport formats on the client and server. Store
info advertises the format, and requests send `X-Maryk-Value-Storage-Format`;
incompatible peers are rejected before decoding or applying requests. This also
protects NANOS DateTime collections, whose released packed pairs can resemble
one current framed value. Upgrade both peers together. Ordinary Float/Double
Protobuf scalar fields retain their wire format.
