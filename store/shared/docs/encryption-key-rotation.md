# Encryption key rotation

`KeyringFieldEncryptionProvider` is an additive envelope around existing
`FieldEncryptionProvider` implementations. New field values are encrypted with
the active provider and stored in a versioned envelope containing its key ID.
The configured providers decrypt envelopes for both active and retained keys.
Unwrapped ciphertext is sent to `legacyProvider`; retain that provider until
the oldest stored data is known to have been migrated. If the existing store
already writes contextual MKE2 fields without keyring envelopes, configure that
existing `ContextualFieldEncryptionProvider` as `legacyProvider` so those values
remain readable while rotation upgrades them.

## Key material is application-owned

The keyring rejects unencodable key IDs and copies its token-read configuration
so later caller changes cannot alter lookup candidates.

The provider and keyring objects do not persist encryption keys. Load encryption
and deterministic-token keys from durable secret storage before opening a store,
and reconstruct the same key IDs and providers after every restart. Losing an
encryption key makes the fields written with it unreadable; losing a retained
token key can make existing sensitive unique-index entries unreachable and can
weaken duplicate detection during rotation.

Do not generate replacement keys at process startup or store raw key bytes beside
the database. Back up the secret-store entries independently, restrict access to
the Maryk process, and restore/test old keys before removing them from the active
deployment. Key IDs in envelopes are selectors, not secret material and not a
substitute for key backup.

## Routine payload-key rotation

Configure `KeyringFieldEncryptionProvider` with a separate `tokenProvider`
and keep that provider stable across writers. Deploy the new and retained
payload key providers to every writer. Switch `activeKeyId` only after all
readers can decrypt both generations. Keep the same token provider for unique
claims and lookups throughout the rollout.

Call `runReEncryptionBatch` repeatedly and persist the returned
`ReEncryptionState` after each batch. Include the model ID, record key, property
reference and complete MKE1 or MKE2 field payload in each encrypted record.
Exclude backend version bytes. Retain old payload keys until current rows,
retained history and recoverable backups no longer need them.

The batch checks the authenticity of a contextual payload even if its envelope
names the active key. A failed check leaves the checkpoint at the previous
batch. Successful writes before the failure can remain committed. A retry
authenticates those payloads without changing their ciphertext.

## Changing the lookup token key

Pause every writer for the affected datastore. Inventory uniqueness and resolve
any pre-existing duplicate ownership before rebuilding. Rebuild current and
required historical indexes under the new token key, verify the result, then
resume writers with one configuration. A portable restore into a new isolated
store can rebuild derived rows under the new provider. Retain the old
deployment and key material through verification and rollback.

FoundationDB persists the token generations that have been active for each
model. A transaction checks that its provider can derive every registered
generation. If another process activates a generation that an older writer
cannot derive, FoundationDB fences that writer before the mutation can commit.
Stop older writers before establishing the fence and supply the existing
lookup and payload keys. The first open checks current and retained historical
claims against their source property values before registering the keys. The
startup check handles up to 1,024 claims per sensitive unique property. Use an
isolated fresh directory when the baseline exceeds that limit or the source
cannot establish ownership. The registry retains generations for the life of
the store. Retire key material by rebuilding into a fresh directory during
the planned cutover.

The generic re-encryption loop deliberately does not provide record discovery,
transaction, or cursor persistence itself: the datastore integration owns
atomicity, ordering, and durable job state. Its record identity fields are
required because MKE2 authenticates the model, key, and property reference; do
not reconstruct or substitute them during rotation. It is not a turnkey atomic
re-encryption operation: run one backend at a time, persist state after every
batch, and make writes idempotent so a crash can safely replay the current batch.
Keep the retained providers and token keys configured while historic rows and
unique indexes are being rebuilt.

Backend integration must preserve unique-index ownership during rebuilding.
FoundationDB, RocksDB and IndexedDB identify existing unique rows before removing
or historicizing retained-token entries; rows owned by another record remain
untouched. Payloads, historic rows, unique-index rows and durable rotation state
must follow the backend's own transaction or resumable job boundary.
