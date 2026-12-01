package maryk.datastore.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import java.util.concurrent.atomic.AtomicInteger
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.RETAINED_DELETED_LIFETIME_PAGE_SIZE
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicRestoreBackup
import maryk.datastore.test.UniqueModel
import maryk.datastore.test.allocationOnlyRestoreModels
import maryk.datastore.test.atomicRestoreModels
import maryk.datastore.test.checkAllocationOnlyRestoreGroup
import maryk.datastore.test.checkAtomicRestore
import maryk.datastore.test.checkCrossModelRestoreFailureAndRetry
import maryk.datastore.test.checkGroupedUniqueSwapHistory
import maryk.datastore.test.checkHistoryMergeAgainstHardDeletedKey
import maryk.datastore.test.checkHistoryMergeAgainstHardDeletedOwner
import maryk.datastore.test.checkHistoryMergeContinuesExistingUniqueOwner
import maryk.datastore.test.checkHistoryMergeUniqueOwnership
import maryk.datastore.test.checkHistoryMergeRejectsTemporaryUniqueDuplicate
import maryk.datastore.test.checkHistoryRestoreRequiresEmptyTargetWithRetainedDeletes
import maryk.datastore.test.historyMergeUniqueBoundaries
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteAtomicRestoreTest {
    @Test
    fun verifiesAnAbsentMergeTargetBeforeSuccessfulReplay() = runBoundedIntegrationTest {
        withRemote { source, remote, target ->
            assertTrue(remote.supportsRestoreTargetAbsence)
            val archive = singleRecordArchive(source)
            assertEquals(1uL, remote.restore(archive, requireEmpty = false).records)
            assertEquals("ha merge record", target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.single().values { value })
        }
    }

    @Test
    fun rejectsAbsentMergeTargetsWhenServerDoesNotAdvertiseVerification() = runBoundedIntegrationTest {
        withRemote(advertiseAbsence = false) { source, remote, target ->
            assertFalse(remote.supportsRestoreTargetAbsence)
            val archive = singleRecordArchive(source)
            assertContains(assertFailsWith<RequestException> {
                remote.restore(archive, requireEmpty = false)
            }.message.orEmpty(), "cannot verify missing records")
            assertFalse(remote.supportsRestoreTargetEmptiness)
            assertContains(assertFailsWith<RequestException> { remote.restore(archive) }.message.orEmpty(), "cannot verify that the restore target is empty")
            assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
            assertEquals(1uL, target.restore(archive).records)
            assertEquals(1uL, remote.restore(archive, requireEmpty = false).records)
        }
    }

    @Test
    fun restoresAtomicTransfersAcrossModelsOverHttp() = runBoundedIntegrationTest {
        withRemote { source, remote, _ -> checkAtomicRestore(source, remote, receiverFirst = true, batchSize = 1u) }
    }

    @Test
    fun populatedHistoryMergeChecksEveryHistoricalUniqueInterval() = runBoundedIntegrationTest {
        for ((start, end) in historyMergeUniqueBoundaries) {
            withRemote { source, target, _ -> checkHistoryMergeUniqueOwnership(source, target, start, end) }
        }
        withRemote { source, target, _ -> checkHistoryMergeRejectsTemporaryUniqueDuplicate(source, target) }
    }

    @Test
    fun historyMergeChecksHardDeletedOwnersAndAllowsTouchingIntervals() = runBoundedIntegrationTest {
        for (incomingVersion in listOf(20uL, 30uL)) {
            withRemote { source, target, _ -> checkHistoryMergeAgainstHardDeletedOwner(source, target, incomingVersion) }
        }
    }

    @Test
    fun delegatedRemoteHistoryMergeChecksHardDeletedOwnersBeyondFirstPage() = runBoundedIntegrationTest {
        withRemote(delegateStore = true) { source, remote, target ->
            val model = UniqueModel
            repeat(RETAINED_DELETED_LIFETIME_PAGE_SIZE) { index ->
                val key = model.key(ByteArray(model.Meta.keyByteSize).also { it[1] = index.toByte() })
                val version = 100uL + index.toULong() * 2uL
                val values = model.create { email with "filler-$index@example.com" }
                target.processUpdate(UpdateResponse(model, AdditionUpdate(key, version, version, 0, false, values)))
                target.processUpdate(UpdateResponse(model, RemovalUpdate(key, version + 1uL, HardDelete)))
            }
            val delegated = object : IsDataStore by remote, VersionedRestoreDataStore by remote {}
            checkHistoryMergeAgainstHardDeletedOwner(source, delegated, incomingVersion = 20uL)
        }
    }

    @Test
    fun remoteHistoryRestoreRejectsTargetContainingOnlyHardDeletedRecords() = runBoundedIntegrationTest {
        withRemote(delegateStore = true) { source, target, _ ->
            checkHistoryRestoreRequiresEmptyTargetWithRetainedDeletes(source, target)
        }
    }

    @Test
    fun remoteHistoryMergeVerifiesHardDeletedKeysBeforePublishingAnyGroup() = runBoundedIntegrationTest {
        for (compacted in listOf(false, true)) {
            for (creationVersion in listOf(20uL, 30uL, 31uL)) {
                withRemote(delegateStore = true) { source, remote, target ->
                    assertTrue(remote.supportsRestoreTargetCreation)
                    checkHistoryMergeAgainstHardDeletedKey(
                        source, remote, creationVersion, "conflicting record data or deletion metadata",
                    ) { throughVersion ->
                        if (compacted) (target as ReplicationTombstoneCompactor).compactReplicationTombstones(throughVersion)
                    }
                }
            }
        }
    }

    @Test
    fun populatedHistoryMergeContinuesAUniqueOwnerLifetime() = runBoundedIntegrationTest {
        withRemote { source, target, _ -> checkHistoryMergeContinuesExistingUniqueOwner(source, target) }
    }

    @Test
    fun groupedUniqueSwapPreservesHistoricalOwnersAcrossRetry() = runBoundedIntegrationTest {
        for (reverse in listOf(false, true)) {
            withRemote { _, remote, _ -> checkGroupedUniqueSwapHistory(remote, reverse) }
        }
    }

    @Test
    fun allocationOnlyRevisionIsAdmittedWithItsEntireGroup() = runBoundedIntegrationTest {
        withRemote(models = allocationOnlyRestoreModels) { source, remote, _ -> checkAllocationOnlyRestoreGroup(source, remote) }
    }

    @Test
    fun crossModelGroupFailureAndRetry() = runBoundedIntegrationTest {
        withRemote { source, remote, _ -> checkCrossModelRestoreFailureAndRetry(source, remote) }
    }

    @Test
    fun authorizesEveryModelBeforeReplayingTheGroup() = runBoundedIntegrationTest {
        for (allowCreationCheck in listOf(false, true)) {
            val creationChecks = AtomicInteger()
            val config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer { request ->
                // The first SimpleMarykModel process check verifies the archive's creation revision.
                request.operation != RemoteStoreOperation.ProcessUpdate || request.modelName != SimpleMarykModel.Meta.name ||
                    allowCreationCheck && creationChecks.getAndIncrement() == 0
            })
            withRemote(config) { source, remote, target ->
                val error = assertFailsWith<IllegalStateException> { checkAtomicRestore(source, remote, receiverFirst = true, batchSize = 1u) }
                assertTrue(error.message.orEmpty().contains("403"))
                val owners = target.execute(UniqueModel.scan(allowTableScan = true)).values.map { it.values { email } }
                assertEquals(if (allowCreationCheck) listOf("transfer@test.com") else emptyList(), owners)
                assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
            }
        }
    }

    @Test
    fun refusesServersWithoutVersionGroupCapabilityBeforeReplay() = runBoundedIntegrationTest {
        withRemote(advertise = false) { source, remote, target ->
            assertFailsWith<RequestException> { checkAtomicRestore(source, remote, receiverFirst = true, batchSize = 1u) }
            assertTrue(target.execute(UniqueModel.scan(allowTableScan = true)).values.isEmpty())
        }
    }

    private suspend fun singleRecordArchive(source: IsDataStore): AtomicRestoreBackup {
        source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha merge record" }))
        return AtomicRestoreBackup().also { source.backup(it) }
    }

    private suspend fun withRemote(
        config: RemoteStoreServerConfig = RemoteStoreServerConfig(),
        advertise: Boolean = true,
        advertiseAbsence: Boolean = true,
        models: Map<UInt, IsRootDataModel> = atomicRestoreModels,
        delegateStore: Boolean = false,
        check: suspend (IsDataStore, RemoteDataStore, IsDataStore) -> Unit,
    ) {
        val source = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        val target = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        val served = when {
            !advertise -> object : IsDataStore by target {}
            !advertiseAbsence -> object : IsDataStore by target, VersionedRestoreDataStore by target {
                override val restoreTargetAbsenceVerifier get() = null
                override val supportsRestoreTargetEmptiness = false
            }
            delegateStore -> object : IsDataStore by target, VersionedRestoreDataStore by target {}
            else -> target
        }
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(served, config) }.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        val client = HttpClient(CIO)
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port", httpClient = client))
            try { check(source, remote, target) } finally { remote.close() }
        } finally {
            client.close()
            server.stop(500, 500)
            source.close()
            target.close()
        }
    }
}
