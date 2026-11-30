package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.LocalDeparture
import maryk.datastore.test.assertLaggedLocalDeparture
import maryk.datastore.test.assertLiveReplayWatermark
import maryk.datastore.test.assertOrderedReconnectAfterSameRevisionRestore
import maryk.datastore.test.assertOrderedReconnectAfterOlderRestore
import maryk.datastore.test.assertOrderedReconnectMatchesPrimary
import maryk.datastore.test.assertOrderedReconnectSchedules
import maryk.datastore.test.assertOrderedReplayStateMachine
import maryk.datastore.test.assertHistoryWindowSoftDelete
import maryk.datastore.test.assertGetUpdatesKeepsRepeatedPositions
import maryk.datastore.test.assertLaggedRefillPosition
import maryk.datastore.test.assertSameKeyRefillPreservesChanges
import maryk.datastore.test.assertRepeatedGetOccurrences
import maryk.datastore.test.assertLaggedSnapshotFlowMatrix
import maryk.datastore.test.assertLaggedUpdateHistorySnapshotOrder
import maryk.datastore.test.assertUpdateHistoryRevisionTies
import maryk.datastore.test.assertUpdateHistoryRefillUsesCurrentSnapshot
import kotlin.test.Test
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes

class LaggedSnapshotFlowTest {
    @Test
    fun replayAdvanceWithoutValueChangeUpdatesLiveRecordRevision() = runTest {
        withStore(false) { assertLiveReplayWatermark(it) }
    }

    @Test
    fun reconnectRefreshesAReplacementRestoredAtTheSameRevision() = runTest {
        withStore(false) { assertOrderedReconnectAfterSameRevisionRestore(it) }
    }

    @Test
    fun reconnectRemovesNewerCacheLifetimeAfterRestoringAnOlderBackup() = runTest(timeout = 3.minutes) {
        withStore(false) { source ->
            withStore(false) { recovered -> assertOrderedReconnectAfterOlderRestore(source, recovered) }
        }
    }

    @Test
    fun getUpdatesKeepsRepeatedPositionsAfterMissingKeyEnters() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) withStore(history, ::assertGetUpdatesKeepsRepeatedPositions)
    }

    @Test
    fun orderedReconnectAppliesEachEventAndMatchesThePrimaryView() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) withStore(history, ::assertOrderedReconnectMatchesPrimary)
    }

    @Test
    fun generatedEditOrdersResumeAfterAnInterruptedOpening() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) withStore(history, ::assertOrderedReconnectSchedules)
    }

    @Test
    fun seededOrderedReplayChecksEveryEvent() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) {
            assertOrderedReplayStateMachine { attempt -> withStore(history, attempt) }
        }
    }

    @Test
    fun softDeleteRespectsNewestFirstWindowMembership() = runTest(timeout = 3.minutes) {
        for (filterSoftDeleted in listOf(false, true)) {
            withStore(true) { assertHistoryWindowSoftDelete(it, filterSoftDeleted) }
        }
    }

    @Test
    fun repeatedGetKeysRetainEveryOccurrence() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) for (filtered in listOf(false, true)) for (projected in listOf(false, true)) {
            withStore(history) { assertRepeatedGetOccurrences(it, filtered, projected) }
        }
    }

    private suspend fun withStore(history: Boolean, block: suspend (IsDataStore) -> Unit) =
        withStore(history, clusterNotices = false, block = block)

    private suspend fun withStore(history: Boolean, clusterNotices: Boolean, block: suspend (IsDataStore) -> Unit) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "lagged-snapshot-$history-${Random.nextInt()}"),
            dataModelsById = mapOf(1u to LaggedSnapshotRecord), keepAllVersions = history, keepUpdateHistoryIndex = history,
            clusterUpdateLogConfiguration = FoundationDBClusterUpdateLogConfiguration(
                enableClusterUpdateLog = clusterNotices,
                clusterUpdateLogConsumerId = "lagged-snapshot",
            ),
        )
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun snapshotsDoNotReplayAlreadyIncludedDeltas() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) withStore(history) { localStore ->
            withStore(history, clusterNotices = true) { clusterStore ->
                // The raw notification collector has no registered query to start the cluster tail.
                assertLaggedSnapshotFlowMatrix(clusterStore, indexDeltaStore = localStore)
            }
        }
    }

    @Test
    fun overtakingPeerDeletionWithoutClusterLogSignalsGap() = runTest(timeout = 3.minutes) {
        val directory = listOf("maryk", "lagged-peer-${Random.nextInt()}")
        suspend fun open() = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = directory,
            dataModelsById = mapOf(1u to LaggedSnapshotRecord),
        )
        val first = open()
        try {
            val peer = open()
            try {
                assertLaggedLocalDeparture(first, LocalDeparture.HardDelete, overtakingStore = peer, expectGap = true)
            } finally {
                peer.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun historySnapshotsRetainActualVersionOrder() = runTest(timeout = 3.minutes) {
        for (projected in listOf(false, true)) withStore(true) {
            assertLaggedUpdateHistorySnapshotOrder(it, projected)
        }
    }

    @Test
    fun historyRefillUsesCurrentValuesAndVersion() = runTest(timeout = 3.minutes) {
        for (projected in listOf(false, true)) withStore(true) {
            assertUpdateHistoryRefillUsesCurrentSnapshot(it, projected)
        }
    }

    @Test
    fun refillPreservesCandidateOrder() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) for (indexed in listOf(false, true)) for (projected in listOf(false, true)) {
            withStore(history) { assertLaggedRefillPosition(it, indexed, projected) }
        }
    }

    @Test
    fun batchRevisionTiesHaveStableHistoryOrder() = runTest(timeout = 3.minutes) {
        for (descendingInput in listOf(false, true)) for (projected in listOf(false, true)) for (limit in listOf(1u, 2u)) {
            withStore(true) { assertUpdateHistoryRevisionTies(it, descendingInput, projected, limit) }
        }
    }
    @Test
    fun sameKeyRefillPreservesInterveningChanges() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) for (indexed in listOf(false, true)) for (projected in listOf(false, true)) {
            withStore(history) { assertSameKeyRefillPreservesChanges(it, indexed, false, projected) }
        }
        for (projected in listOf(false, true)) {
            withStore(true) { assertSameKeyRefillPreservesChanges(it, false, true, projected) }
        }
    }

}
