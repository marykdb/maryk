# Services, clients and synchronization

An application can use the same model for storage, a small read response and
a pending edit. Each boundary still needs a decision about who may read, write
or retain the data. Use a plain store when no service boundary is needed.

## Choose the parts you need

| Module | Responsibility |
| --- | --- |
| `:core` | Typed fields, paths, selections, projections and query construction |
| `:serialization` | DTO mappings, serialization adapters and a numbered payload codec |
| `:sync` | Device codec, confirmed records, pending requests, cursors and snapshot feeds |
| `:service` | Typed reads, commands, dataset routes and contract export |
| `:client` | Typed dataset channels, drafts and local synchronization |
| `:service:engine` | Persistent JVM repository over a supplied datastore |

These are optional dependencies. A server may keep its own repositories and
use just the typed service boundaries. The persistent dataset adapter has a
separate envelope and reserved ids. It is intended for new datasets.

## Authorize reads and writes

A `ReadService` resolves a grant before loading and checks the grant again before
publication. Include the actor, resource and relevant scope in equality. A narrow
query can return the final view directly. Expose a smaller response type if a
client needs fewer fields than the stored record.

A `CommandService` checks access before receiving input. Use `executeWithGrant`
when preparing a patch against an authorized view. The write handler must check
the revision and any permission that can change inside the write transaction.
A separate preflight check cannot make two independent systems atomic.

`ServiceMethod` pairs input and output serializers. A dataset binds typed
routes to a repository, a public view, input validation and transition checks.
Use the same contracts to generate client descriptions. Check the exported
fields and transport names before publishing a contract.

## Use a repository you already own

The application supplies the access function, repository and response writer.
For a read whose loader already returns the public view, use a direct service.

```kotlin
val reads = ReadService.direct(::resolveGrant, repository::loadSummary)
reads.execute(call) { summary -> call.respond(summary) }

val commands = CommandService<ApplicationCall, Grant> { resolveGrant(this) }
commands.execute(call, { receive<Edit>() }) { grant, edit ->
    repository.saveIfCurrent(grant, edit)
}
```

Here `resolveGrant` returns the current grant or handles denial and returns
null. Include the principal and resource in grant equality. Check the revision
inside `saveIfCurrent`. A read or command on an existing repository has no
dependency on the client module.

## Build a dataset

Start with the `Message` binding from [Kotlin records](../serialization/README.md).
The view here is the complete message. Choose a narrower view for a public list.

```kotlin
import maryk.contract.dataset

val notes = MessageModel.dataset(10u, "notes")
```

Supply a repository or open `maryk.engine.Store` on the JVM. The factory receives
the registered roots and returns a store with retained versions and update
history. The adapter reserves model ids 1 and 2, accepts dataset ids from 10
and owns the store until close. Use a separate directory if an id is already
in use. The [RocksDB example](engine/src/test/kotlin/maryk/engine/StoreTest.kt)
exercises restart, replay, conflict and a second model in the same store.

## Handle an interrupted edit

For a dataset-backed editor, stage the proposed value with the previous
record. The channel takes the original key and revision from that record.

```kotlin
channel.stage(edited, previous = original)
channel.exchange()
val outcomes = channel.results
```

If the connection drops, retry `exchange()` on the same queue. Calling
`stage` again creates another request id.


1. Create a `Draft` from the confirmed record. Keep the key and original
   revision while the user edits. Validate the proposed value before submitting.
2. Queue a write under a stable request id. On an uncertain outcome retry that
   same request. Reusing an id for changed input is an error.
3. Exchange pending writes and changes through a `Channel`. A `Replica` keeps
   confirmed rows separate from pending work. An empty change batch can still
   carry an acknowledgement. Do not clear the local state just because the
   server returned no rows.
4. On conflict, compare the draft with the current authorized record using
   `conflictsWith`. The application decides whether to rebase or ask the user.
5. On sign-out or loss of access, lock the replica and invalidate the session.
   Define a retention policy for the underlying document. A lock alone is not
   an erasure policy.

The application owns the HTTP session, credential refresh, retry policy and cancellation. Invalidate outstanding work on a change of user.

A snapshot feed is useful for a live view that does not need a local journal.
Use the [store update API](../core/docs/query.md) when consuming raw datastore
changes. A filtered result, an offline replica and a backup serve different
purposes.

## Which parts belong together?

A plain Maryk store needs none of these modules. Keep application permissions,
HTTP routing and credentials in the application. A typed dataset connects
Maryk record fields, revisions, writes and history to a transport. The optional
engine supplies persistence. Use `ReadService` or `CommandService` independently
of that engine when an existing application already owns its repository.

Use `Channel` when you need to stage typed writes in a `Replica` and exchange pending writes and revision information with a dataset. Depend directly on service for reads and commands without local replication.
