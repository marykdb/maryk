package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertSharedRevisionLocalDeparture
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
import maryk.createTestDBFolder
import maryk.deleteFolder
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
    fun reconnectRemovesNewerCacheLifetimeAfterRestoringAnOlderBackup() = runTest() {
        withStore(false) { source ->
            withStore(false) { recovered -> assertOrderedReconnectAfterOlderRestore(source, recovered) }
        }
    }

    @Test
    fun getUpdatesKeepsRepeatedPositionsAfterMissingKeyEnters() = runTest {
        for (history in listOf(false, true)) withStore(history, ::assertGetUpdatesKeepsRepeatedPositions)
    }

    @Test
    fun orderedReconnectAppliesEachEventAndMatchesThePrimaryView() = runTest {
        for (history in listOf(false, true)) withStore(history, ::assertOrderedReconnectMatchesPrimary)
    }

    @Test
    fun generatedEditOrdersResumeAfterAnInterruptedOpening() = runTest {
        for (history in listOf(false, true)) withStore(history, ::assertOrderedReconnectSchedules)
    }

    @Test
    fun seededOrderedReplayChecksEveryEvent() = runTest(timeout = 3.minutes) {
        for (history in listOf(false, true)) {
            assertOrderedReplayStateMachine { attempt -> withStore(history, attempt) }
        }
    }

    @Test
    fun softDeleteRespectsNewestFirstWindowMembership() = runTest {
        for (filterSoftDeleted in listOf(false, true)) {
            withStore(true) { assertHistoryWindowSoftDelete(it, filterSoftDeleted) }
        }
    }

    @Test
    fun repeatedGetKeysRetainEveryOccurrence() = runTest {
        for (history in listOf(false, true)) for (filtered in listOf(false, true)) for (projected in listOf(false, true)) {
            withStore(history) { assertRepeatedGetOccurrences(it, filtered, projected) }
        }
    }

    private suspend fun withStore(history: Boolean, block: suspend (IsDataStore) -> Unit) {
        val folder = createTestDBFolder("lagged-snapshot-$history")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to LaggedSnapshotRecord),
            keepAllVersions = history, keepUpdateHistoryIndex = history)
        try {
            block(store)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun ordinarySameKeyEditsAtOneRevisionKeepTheLiveViewConsistent() = runTest {
        for (history in listOf(false, true)) withStore(history, ::assertSharedRevisionLocalDeparture)
    }

    @Test
    fun snapshotsDoNotReplayAlreadyIncludedDeltas() = runTest() {
        for (history in listOf(false, true)) withStore(history, ::assertLaggedSnapshotFlowMatrix)
    }

    @Test
    fun historySnapshotsRetainActualVersionOrder() = runTest() {
        for (projected in listOf(false, true)) withStore(true) {
            assertLaggedUpdateHistorySnapshotOrder(it, projected)
        }
    }

    @Test
    fun historyRefillUsesCurrentValuesAndVersion() = runTest() {
        for (projected in listOf(false, true)) withStore(true) {
            assertUpdateHistoryRefillUsesCurrentSnapshot(it, projected)
        }
    }

    @Test
    fun refillPreservesCandidateOrder() = runTest() {
        for (history in listOf(false, true)) for (indexed in listOf(false, true)) for (projected in listOf(false, true)) {
            withStore(history) { assertLaggedRefillPosition(it, indexed, projected) }
        }
    }

    @Test
    fun batchRevisionTiesHaveStableHistoryOrder() = runTest() {
        for (descendingInput in listOf(false, true)) for (projected in listOf(false, true)) for (limit in listOf(1u, 2u)) {
            withStore(true) { assertUpdateHistoryRevisionTies(it, descendingInput, projected, limit) }
        }
    }
    @Test
    fun sameKeyRefillPreservesInterveningChanges() = runTest() {
        for (history in listOf(false, true)) for (indexed in listOf(false, true)) for (projected in listOf(false, true)) {
            withStore(history) { assertSameKeyRefillPreservesChanges(it, indexed, false, projected) }
        }
        for (projected in listOf(false, true)) {
            withStore(true) { assertSameKeyRefillPreservesChanges(it, false, true, projected) }
        }
    }

}
