package maryk.datastore.foundationdb.model

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.StorageException
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.runBoundedIntegrationTest
import maryk.datastore.foundationdb.FoundationDBMigrationLeaseConfiguration
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

class FoundationDBMigrationLeaseTest {
    @Test
    fun leaseConfigurationRejectsInvalidTiming() {
        assertFailsWith<IllegalArgumentException> {
            FoundationDBMigrationLeaseConfiguration(migrationLeaseTimeoutMs = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            FoundationDBMigrationLeaseConfiguration(migrationLeaseHeartbeatMs = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            FoundationDBMigrationLeaseConfiguration(
                migrationLeaseTimeoutMs = 100,
                migrationLeaseHeartbeatMs = 100,
            )
        }
    }

    @Test
    fun heartbeatRenewsLeaseAndPreventsTakeover() = runBoundedIntegrationTest {
        val dirPath = listOf("maryk", "test", "fdb-lease-heartbeat", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to SimpleMarykModel)
        )

        val modelPrefix = dataStore.getTableDirs(1u).modelPrefix
        val ownerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val contenderScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val ownerLease = FoundationDBMigrationLease(
            tc = dataStore.tc,
            modelPrefixesById = mapOf(1u to modelPrefix),
            scope = ownerScope,
            leaseTimeoutMs = 1_500,
            heartbeatIntervalMs = 100,
        )
        val contenderLease = FoundationDBMigrationLease(
            tc = dataStore.tc,
            modelPrefixesById = mapOf(1u to modelPrefix),
            scope = contenderScope,
            leaseTimeoutMs = 1_500,
            heartbeatIntervalMs = 100,
        )

        try {
            assertTrue(ownerLease.tryAcquire(1u, "migration-v1-v2"))
            repeat(5) {
                delay(250.milliseconds)
                assertFalse(contenderLease.tryAcquire(1u, "migration-v1-v2"))
            }
        } finally {
            ownerLease.release(1u, "migration-v1-v2")
            contenderLease.release(1u, "migration-v1-v2")
            ownerScope.cancel()
            contenderScope.cancel()
            dataStore.close()
        }
    }

    @Test
    fun expiredLeaseCanBeTakenOverWithoutHeartbeatRenewal() = runBoundedIntegrationTest {
        val dirPath = listOf("maryk", "test", "fdb-lease-timeout", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to SimpleMarykModel)
        )

        val modelPrefix = dataStore.getTableDirs(1u).modelPrefix
        val ownerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val contenderScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val ownerLease = FoundationDBMigrationLease(
            tc = dataStore.tc,
            modelPrefixesById = mapOf(1u to modelPrefix),
            scope = ownerScope,
            leaseTimeoutMs = 400,
            heartbeatIntervalMs = 5_000,
        )
        val contenderLease = FoundationDBMigrationLease(
            tc = dataStore.tc,
            modelPrefixesById = mapOf(1u to modelPrefix),
            scope = contenderScope,
            leaseTimeoutMs = 400,
            heartbeatIntervalMs = 5_000,
        )

        try {
            assertTrue(ownerLease.tryAcquire(1u, "migration-v1-v2"))
            delay(900.milliseconds)
            assertTrue(contenderLease.tryAcquire(1u, "migration-v1-v2"))
        } finally {
            ownerLease.release(1u, "migration-v1-v2")
            contenderLease.release(1u, "migration-v1-v2")
            ownerScope.cancel()
            contenderScope.cancel()
            dataStore.close()
        }
    }

    @Test
    fun retriedAcquireUsesTheRetryAttemptTime() = runBoundedIntegrationTest {
        val dirPath = listOf("maryk", "test", "fdb-lease-retry", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to SimpleMarykModel)
        )

        val modelPrefix = dataStore.getTableDirs(1u).modelPrefix
        val key = packKey(modelPrefix, modelMigrationLeaseKey)
        val ownerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val contenderScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val ownerLease = FoundationDBMigrationLease(
            tc = ConflictOnFirstAttemptTransactionContext(dataStore.tc, key),
            modelPrefixesById = mapOf(1u to modelPrefix),
            scope = ownerScope,
            leaseTimeoutMs = 100,
            heartbeatIntervalMs = 5_000,
        )
        val contenderLease = FoundationDBMigrationLease(
            tc = dataStore.tc,
            modelPrefixesById = mapOf(1u to modelPrefix),
            scope = contenderScope,
            leaseTimeoutMs = 100,
            heartbeatIntervalMs = 5_000,
        )

        try {
            assertTrue(ownerLease.tryAcquire(1u, "migration-v1-v2"))
            assertFalse(contenderLease.tryAcquire(1u, "migration-v1-v2"))
        } finally {
            ownerLease.release(1u, "migration-v1-v2")
            contenderLease.release(1u, "migration-v1-v2")
            ownerScope.cancel()
            contenderScope.cancel()
            dataStore.close()
        }
    }

    @Test
    fun heartbeatRetryCannotRenewAnExpiredLeaseOrAReplacement() = runBoundedIntegrationTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = listOf("maryk", "test", "heartbeat-retry", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val prefix = store.getTableDirs(1u).modelPrefix
        val key = packKey(prefix, modelMigrationLeaseKey)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var now = 10L
        var conflict = false
        val retrying = object : TransactionContext by store.tc {
            override fun <T> run(block: (Transaction) -> T): T = store.tc.run { transaction ->
                block(transaction).also {
                    if (conflict) {
                        conflict = false
                        store.tc.run { peer ->
                            peer.set(key, checkNotNull(peer.get(key).awaitResult()))
                        }
                        now = 110L
                    }
                }
            }
        }
        val worker = FoundationDBMigrationLease(retrying, mapOf(1u to prefix), scope,
            leaseTimeoutMs = 100, heartbeatIntervalMs = 10_000, clockMillis = { now })
        val peer = FoundationDBMigrationLease(store.tc, mapOf(1u to prefix), scope,
            leaseTimeoutMs = 100, heartbeatIntervalMs = 10_000, clockMillis = { now })
        try {
            assertTrue(worker.tryAcquire(1u, "upgrade"))
            now = 50L
            conflict = true
            assertFalse(worker.renew(1u, "upgrade", 1uL))
            assertFalse(conflict)
            assertTrue(peer.tryAcquire(1u, "upgrade"))
            assertFalse(worker.renew(1u, "upgrade", 1uL))
            worker.release(1u, "upgrade")
            store.tc.run { peer.requireOwnership(it, 1u, "upgrade") }
        } finally {
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun malformedPersistedLeaseCannotBeReplacedOrResetItsFence() = runBoundedIntegrationTest {
        val dataStore = FoundationDBDataStore.open(
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = listOf("maryk", "test", "fdb-malformed-lease", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val prefix = dataStore.getTableDirs(1u).modelPrefix
        val key = packKey(prefix, modelMigrationLeaseKey)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val lease = FoundationDBMigrationLease(dataStore.tc, mapOf(1u to prefix), scope)
        try {
            val valid = "v=1\nowner=peer\nmigration=upgrade\nexpires=0\nfence=42\n"
            val damaged = listOf(
                valid.replace("migration=upgrade", "migration="),
                valid.replace("owner=peer", "owner= "),
                valid.replace("expires=0", "expires=invalid"),
                valid.replace("fence=42", "fence=invalid"),
                valid + "fence=0\n",
                valid.replace("v=1", "v=3"),
            ).map { it.encodeToByteArray() } + listOf(valid.encodeToByteArray() + 0xff.toByte())
            for (bytes in damaged) {
                dataStore.tc.run { it.set(key, bytes) }
                assertFailsWith<StorageException> { lease.tryAcquire(1u, "upgrade") }
                assertContentEquals(bytes, dataStore.tc.run { it.get(key).awaitResult() })
            }
            dataStore.tc.run { it.set(key, valid.encodeToByteArray()) }
            for (id in listOf("", "one\ntwo", "one\rtwo")) {
                assertFailsWith<StorageException> { lease.tryAcquire(1u, id) }
            }
            assertContentEquals(valid.encodeToByteArray(), dataStore.tc.run { it.get(key).awaitResult() })
            assertTrue(lease.tryAcquire(1u, "upgrade"))
            val renewed = dataStore.tc.run { it.get(key).awaitResult()?.decodeToString() }
            assertTrue(renewed.orEmpty().lineSequence().any { it == "fence=43" })
            lease.release(1u, "upgrade")
        } finally {
            scope.cancel()
            dataStore.close()
        }
    }

    @Test
    fun transactionalGuardRejectsSynchronousWriteAfterOwnershipReplacement() = runBoundedIntegrationTest {
        val dirPath = listOf("maryk", "test", "fdb-lease-fenced-write", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val modelPrefix = dataStore.getTableDirs(1u).modelPrefix
        val leaseKey = packKey(modelPrefix, modelMigrationLeaseKey)
        val protectedKey = packKey(modelPrefix, byteArrayOf(99))
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val lease = FoundationDBMigrationLease(dataStore.tc, mapOf(1u to modelPrefix), scope)
        try {
            assertTrue(lease.tryAcquire(1u, "migration-v1-v2"))
            val persistedLease = dataStore.tc.run { transaction ->
                transaction.get(leaseKey).awaitResult()?.decodeToString()
            }
            assertTrue(persistedLease?.startsWith("v=1\n") == true)
            assertTrue(persistedLease.contains("fence="))
            dataStore.tc.run { transaction ->
                transaction.set(
                    leaseKey,
                    "v=1\nowner=contender\nmigration=migration-v1-v2\nexpires=${Long.MAX_VALUE}\n".encodeToByteArray(),
                )
            }
            assertFailsWith<FoundationDBMigrationLeaseLostException> {
                dataStore.tc.run { transaction ->
                    lease.requireOwnership(transaction, 1u, "migration-v1-v2")
                    transaction.set(protectedKey, byteArrayOf(1))
                }
            }
            assertNull(dataStore.tc.run { transaction -> transaction.get(protectedKey).awaitResult() })
        } finally {
            scope.cancel()
            dataStore.close()
        }
    }

    @Test
    fun fencedProgressRenewsBeforeExpiryEvenWithoutHeartbeat() = runBoundedIntegrationTest<Unit> {
        val dataStore = FoundationDBDataStore.open(
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = listOf("maryk", "test", "fdb-progress-lease", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        val prefix = dataStore.getTableDirs(1u).modelPrefix
        val key = packKey(prefix, modelMigrationLeaseKey)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        var now = 1000L
        val lease = FoundationDBMigrationLease(dataStore.tc, mapOf(1u to prefix), scope,
            leaseTimeoutMs = 100_000, heartbeatIntervalMs = 40_000, clockMillis = { now })
        try {
            assertTrue(lease.tryAcquire(1u, "upgrade"))
            now = 71_000
            dataStore.tc.run { lease.requireOwnership(it, 1u, "upgrade") }
            val renewed = dataStore.tc.run { it.get(key).awaitResult()?.decodeToString() }
            assertTrue(renewed.orEmpty().lineSequence().any { it == "expires=171000" })
            now = 120_000
            dataStore.tc.run { lease.requireOwnership(it, 1u, "upgrade") }
            now = 171_000
            assertFailsWith<FoundationDBMigrationLeaseLostException> {
                dataStore.tc.run { lease.requireOwnership(it, 1u, "upgrade") }
            }
        } finally {
            scope.cancel()
            dataStore.close()
        }
    }

    private class ConflictOnFirstAttemptTransactionContext(
        private val delegate: TransactionContext,
        private val conflictKey: ByteArray,
    ) : TransactionContext by delegate {
        private var attempts = 0

        override fun <T> run(block: (Transaction) -> T): T = delegate.run { transaction ->
            block(transaction).also {
                if (attempts++ == 0) {
                    delegate.run { conflictTransaction ->
                        val expired = "v=1\nowner=peer\nmigration=migration-v1-v2\nexpires=0\nfence=1\n"
                        conflictTransaction.set(conflictKey, expired.encodeToByteArray())
                    }
                    runBlocking { delay(300.milliseconds) }
                }
            }
        }
    }
}
