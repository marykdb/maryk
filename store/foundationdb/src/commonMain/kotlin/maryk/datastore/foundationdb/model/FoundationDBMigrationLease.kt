package maryk.datastore.foundationdb.model

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import maryk.foundationdb.TransactionContext
import maryk.foundationdb.Transaction
import maryk.core.exceptions.StorageException
import maryk.core.models.migration.MigrationLease
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import kotlin.random.Random
import kotlin.text.CharacterCodingException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

internal class FoundationDBMigrationLease(
    private val tc: TransactionContext,
    private val modelPrefixesById: Map<UInt, ByteArray>,
    private val scope: CoroutineScope,
    private val leaseTimeoutMs: Long = 30_000L,
    private val heartbeatIntervalMs: Long = 10_000L,
    private val isStoreClosing: () -> Boolean = { false },
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MigrationLease {
    private val ownerToken = Random.nextLong().toString()
    private val heartbeatJobs = atomic<Map<UInt, Job>>(emptyMap())
    private val ownerships = atomic<Map<UInt, LeaseOwnership>>(emptyMap())
    private val fencingTokens = atomic<Map<UInt, ULong>>(emptyMap())
    private val lossReasons = atomic<Map<UInt, String>>(emptyMap())

    override suspend fun tryAcquire(modelId: UInt, migrationId: String): Boolean {
        val key = modelPrefixesById[modelId]?.let { packKey(it, modelMigrationLeaseKey) } ?: return false

        if (migrationId.isBlank() || '\r' in migrationId || '\n' in migrationId) {
            throw StorageException("Invalid FoundationDB migration lease ID")
        }
        val acquired = tc.run { tr ->
            val existing = tr.get(key).awaitResult()?.let(LeaseRecord::fromPersistedBytes)
            val nowMs = clockMillis()
            val expiresAtMs = nowMs.plusSaturating(leaseTimeoutMs)
            if (existing != null && existing.expiresAtMs > nowMs && existing.ownerToken != ownerToken) {
                null
            } else {
                val fencingToken = existing?.fencingToken.nextFencingToken(modelId, migrationId)
                LeaseRecord(ownerToken, migrationId, expiresAtMs, fencingToken).also { record ->
                    tr.set(key, record.toPersistedBytes())
                }
            }
        }

        if (acquired != null) {
            lossReasons.update { it - modelId }
            fencingTokens.update { it + (modelId to acquired.fencingToken) }
            bindOwner(modelId, migrationId)
            startHeartbeat(modelId, migrationId, acquired.fencingToken)
        }
        return acquired != null
    }

    suspend fun bindOwner(modelId: UInt, migrationId: String) {
        val ownerJob = currentCoroutineContext()[Job]
            ?: throw IllegalStateException("Migration lease owner requires a coroutine Job")
        assertPersistedOwnership(modelId, migrationId)
        ownerships.update { it + (modelId to LeaseOwnership(migrationId, ownerJob)) }
    }

    suspend fun assertOwnership(modelId: UInt, migrationId: String) {
        val ownership = ownerships.value[modelId]
        if (ownership?.migrationId != migrationId || ownership.ownerJob != currentCoroutineContext()[Job]) {
            throw leaseLost(modelId, migrationId, "migration job no longer owns the lease")
        }
        assertPersistedOwnership(modelId, migrationId)
    }

    fun leaseLossReason(modelId: UInt, migrationId: String): String? =
        lossReasons.value[modelId]?.takeIf {
            ownerships.value[modelId]?.migrationId == migrationId
        }

    fun requireOwnership(transaction: Transaction, modelId: UInt, migrationId: String) {
        val key = modelPrefixesById[modelId]?.let { packKey(it, modelMigrationLeaseKey) }
            ?: throw leaseLost(modelId, migrationId, "model lease key is unavailable")
        val existing = transaction.get(key).awaitResult()?.let(LeaseRecord::fromPersistedBytes)
        val expectedFencingToken = fencingTokens.value[modelId]
        val nowMs = clockMillis()
        if (
            existing?.ownerToken != ownerToken ||
            existing.migrationId != migrationId ||
            existing.fencingToken != expectedFencingToken ||
            existing.expiresAtMs <= nowMs
        ) {
            val cause = leaseLost(modelId, migrationId, "persisted ownership changed or expired")
            throw cause
        }
        // A progressing migration can renew in the same fenced transaction if the
        // background heartbeat is delayed. The expiry check above forbids revival.
        if (existing.expiresAtMs <= nowMs.plusSaturating(heartbeatIntervalMs)) {
            transaction.set(key, existing.copy(expiresAtMs = nowMs.plusSaturating(leaseTimeoutMs)).toPersistedBytes())
        }
    }

    override suspend fun release(modelId: UInt, migrationId: String) {
        heartbeatJobs.value[modelId]?.cancel()
        heartbeatJobs.update { it - modelId }
        ownerships.update { it - modelId }
        val expectedFencingToken = fencingTokens.value[modelId]
        fencingTokens.update { it - modelId }

        val key = modelPrefixesById[modelId]?.let { packKey(it, modelMigrationLeaseKey) } ?: return
        try {
            tc.run { tr ->
                val existing = tr.get(key).awaitResult()?.let(LeaseRecord::fromPersistedBytes)
                if (
                    existing?.ownerToken == ownerToken &&
                    existing.migrationId == migrationId &&
                    existing.fencingToken == expectedFencingToken
                ) {
                    // Retain the last fencing token so a later acquisition is strictly monotonic.
                    tr.set(key, existing.copy(expiresAtMs = 0L).toPersistedBytes())
                }
            }
        } catch (error: IllegalStateException) {
            // Native close may be required to abort a blocking FDB future before this canceled
            // background job reaches finally. The live lease then expires normally.
            if (!isStoreClosing()) throw error
        }
    }

    private fun startHeartbeat(modelId: UInt, migrationId: String, fencingToken: ULong) {
        heartbeatJobs.value[modelId]?.cancel()
        val job = scope.launch {
            while (true) {
                delay(heartbeatIntervalMs.milliseconds)
                val shouldContinue = try {
                    renew(modelId, migrationId, fencingToken)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    if (isStoreClosing() || fencingTokens.value[modelId] != fencingToken) return@launch
                    cancelOwner(modelId, migrationId, "heartbeat failed: ${error.message ?: "unknown error"}")
                    return@launch
                }
                if (!shouldContinue) {
                    if (fencingTokens.value[modelId] != fencingToken) return@launch
                    cancelOwner(modelId, migrationId, "persisted ownership changed or expired")
                    return@launch
                }
            }
        }
        heartbeatJobs.update { it + (modelId to job) }
    }

    internal fun renew(modelId: UInt, migrationId: String, fencingToken: ULong): Boolean {
        val key = modelPrefixesById[modelId]?.let { packKey(it, modelMigrationLeaseKey) } ?: return false
        return tc.run { transaction ->
            val existing = transaction.get(key).awaitResult()?.let(LeaseRecord::fromPersistedBytes)
            val nowMs = clockMillis()
            if (
                existing?.ownerToken == ownerToken &&
                existing.migrationId == migrationId &&
                existing.fencingToken == fencingToken &&
                existing.expiresAtMs > nowMs
            ) {
                transaction.set(key, existing.copy(expiresAtMs = nowMs.plusSaturating(leaseTimeoutMs)).toPersistedBytes())
                true
            } else false
        }
    }

    private suspend fun assertPersistedOwnership(modelId: UInt, migrationId: String) {
        val key = modelPrefixesById[modelId]?.let { packKey(it, modelMigrationLeaseKey) }
            ?: throw leaseLost(modelId, migrationId, "model lease key is unavailable")
        val ownsLease = try {
            tc.run { tr ->
                val existing = tr.get(key).awaitResult()?.let(LeaseRecord::fromPersistedBytes)
                val nowMs = clockMillis()
                existing?.ownerToken == ownerToken &&
                    existing.migrationId == migrationId &&
                    existing.fencingToken == fencingTokens.value[modelId] &&
                    existing.expiresAtMs > nowMs
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (isStoreClosing()) throw CancellationException("Datastore closing")
            val cause = leaseLost(modelId, migrationId, "ownership check failed: ${error.message ?: "unknown error"}")
            cancelOwner(modelId, migrationId, cause)
            throw cause
        }
        if (!ownsLease) {
            val cause = leaseLost(modelId, migrationId, "persisted ownership changed or expired")
            cancelOwner(modelId, migrationId, cause)
            throw cause
        }
    }

    private fun cancelOwner(modelId: UInt, migrationId: String, reason: String) {
        cancelOwner(modelId, migrationId, leaseLost(modelId, migrationId, reason))
    }

    private fun cancelOwner(
        modelId: UInt,
        migrationId: String,
        cause: FoundationDBMigrationLeaseLostException,
    ) {
        lossReasons.update { it + (modelId to (cause.message ?: "FoundationDB migration lease lost")) }
        ownerships.value[modelId]
            ?.takeIf { it.migrationId == migrationId }
            ?.ownerJob
            ?.cancel(cause)
    }

    private fun leaseLost(modelId: UInt, migrationId: String, reason: String) =
        FoundationDBMigrationLeaseLostException(
            "FoundationDB migration lease lost for model $modelId migration $migrationId: $reason"
        )

    private data class LeaseOwnership(
        val migrationId: String,
        val ownerJob: Job,
    )

    private data class LeaseRecord(
        val ownerToken: String,
        val migrationId: String,
        val expiresAtMs: Long,
        val fencingToken: ULong,
    ) {
        fun toPersistedBytes(): ByteArray = buildString {
            // Keep the established header version so rolling-upgrade readers retain ownership
            // semantics. Older readers ignore the additional fencing field.
            append("v=1\n")
            append("owner=").append(ownerToken).append('\n')
            append("migration=").append(migrationId).append('\n')
            append("expires=").append(expiresAtMs).append('\n')
            append("fence=").append(fencingToken).append('\n')
        }.encodeToByteArray(throwOnInvalidSequence = true)

        companion object {
            fun fromPersistedBytes(bytes: ByteArray): LeaseRecord {
                val text = try {
                    bytes.decodeToString(throwOnInvalidSequence = true)
                } catch (error: CharacterCodingException) {
                    throw StorageException("Malformed persisted FoundationDB migration lease", error)
                }
                val entries = mutableMapOf<String, String>()
                for (line in text.lineSequence()) {
                    if (line.isEmpty()) continue
                    val split = line.indexOf('=')
                    if (split <= 0 || entries.put(line.substring(0, split), line.substring(split + 1)) != null) malformed()
                }
                val version = entries["v"]
                if (version != "1" && version != "2") {
                    throw StorageException("Unsupported persisted FoundationDB migration lease version")
                }
                val owner = entries["owner"]?.takeIf(String::isNotBlank) ?: malformed()
                val migration = entries["migration"]?.takeIf(String::isNotBlank) ?: malformed()
                val expires = entries["expires"]?.toLongOrNull() ?: malformed()
                val fence = entries["fence"]
                // A v1 row without a fence predates fencing. An explicitly invalid fence
                // in a present row cannot establish which generation may write.
                val fencingToken = if (fence == null && version == "1") 0uL
                    else fence?.toULongOrNull() ?: malformed()
                return LeaseRecord(owner, migration, expires, fencingToken)
            }

            private fun malformed(): Nothing =
                throw StorageException("Malformed persisted FoundationDB migration lease")
        }
    }
}

private fun ULong?.nextFencingToken(modelId: UInt, migrationId: String): ULong = when (this) {
    null -> 1uL
    ULong.MAX_VALUE -> throw IllegalStateException(
        "FoundationDB migration fencing token exhausted for model $modelId migration $migrationId"
    )
    else -> this + 1uL
}

internal class FoundationDBMigrationLeaseLostException(message: String) : CancellationException(message)

private fun Long.plusSaturating(value: Long): Long =
    if (this > Long.MAX_VALUE - value) Long.MAX_VALUE else this + value
