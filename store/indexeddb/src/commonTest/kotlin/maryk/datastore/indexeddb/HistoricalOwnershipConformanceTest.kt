package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.scan
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.test.HistoricalOwner
import maryk.datastore.test.assertExplicitKeyAndReferenceMigration
import maryk.datastore.test.HistoricalOwnershipConformance
import maryk.datastore.test.historicalOwnershipModels
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

class HistoricalOwnershipConformanceTest {
    private val cases = HistoricalOwnershipConformance { name ->
        installIndexedDbForTests()
        IndexedDbDataStore.open(
            databaseName = "$name-${Random.nextInt()}",
            keepAllVersions = true,
            keepUpdateHistoryIndex = true,
            dataModelsById = historicalOwnershipModels,
        )
    }

    @Test
    fun explicitKeyRewritePreservesReferencesHistoryAndUniqueClaims() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val scope = Random.nextInt()
        assertExplicitKeyAndReferenceMigration { role, models ->
            IndexedDbDataStore.open("explicit-key-rewrite-$scope-$role", models,
                keepAllVersions = true, keepUpdateHistoryIndex = true)
        }
    }

    @Test
    fun tiedHistorySurvivesAnInterruptedRestoreAndRetry() = runTest(timeout = 3.minutes) {
        cases.tiedHistorySurvivesAnInterruptedRestoreAndRetry()
    }

    @Test
    fun reversedRecordHistoriesPreserveUniqueOwnership() = runTest(timeout = 3.minutes) {
        cases.reversedRecordHistoriesPreserveUniqueOwnership()
    }

    @Test
    fun equalVersionTransfersRetainAppliedOrder() = runTest(timeout = 3.minutes) {
        cases.equalVersionTransfersRetainAppliedOrder()
    }

    @Test
    fun hardDeletedKeyReusePreservesHistoricalIncarnations() = runTest(timeout = 3.minutes) {
        cases.hardDeletedKeyReusePreservesHistoricalIncarnations()
    }

    @Test
    fun editingAndErasingPreviousOwnerPreservesEqualVersionTransfer() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("historic-owner-edit-${Random.nextInt()}",
            historicalOwnershipModels, keepAllVersions = true)
        val previous = Key<HistoricalOwner>(ByteArray(16) { 1 })
        val replacement = Key<HistoricalOwner>(ByteArray(16) { 2 })
        suspend fun add(key: Key<HistoricalOwner>, version: ULong) {
            val result = store.processUpdate(UpdateResponse(HistoricalOwner, AdditionUpdate(key, version, version, 0, false,
                HistoricalOwner.create { code with "shared"; body with "original" })))
            assertIs<AddSuccess<HistoricalOwner>>(assertIs<AddResponse<HistoricalOwner>>(result.result).statuses.single())
        }
        suspend fun assertOwner(version: ULong) {
            val result = store.execute(HistoricalOwner.scan(
                where = Equals(HistoricalOwner.code.ref() with "shared"), toVersion = version))
            assertEquals(listOf(replacement), result.values.map { it.key })
        }
        try {
            add(previous, 10uL)
            val release = store.processUpdate(UpdateResponse(HistoricalOwner, ChangeUpdate(previous, 20uL, 0,
                listOf(ObjectSoftDeleteChange(true)))))
            assertIs<ChangeSuccess<HistoricalOwner>>(assertIs<ChangeResponse<HistoricalOwner>>(release.result).statuses.single())
            add(replacement, 20uL)
            val edit = store.processUpdate(UpdateResponse(HistoricalOwner, ChangeUpdate(previous, 25uL, 0,
                listOf(Change(HistoricalOwner.body.ref() with "edited while deleted")))))
            assertIs<ChangeSuccess<HistoricalOwner>>(assertIs<ChangeResponse<HistoricalOwner>>(edit.result).statuses.single())
            assertOwner(25uL)
            val erase = store.processUpdate(UpdateResponse(HistoricalOwner, RemovalUpdate(previous, 30uL, HardDelete)))
            assertIs<DeleteSuccess<HistoricalOwner>>(assertIs<DeleteResponse<HistoricalOwner>>(erase.result).statuses.single())
            assertOwner(20uL)
            assertOwner(25uL)
        } finally {
            store.close()
        }
    }
}
