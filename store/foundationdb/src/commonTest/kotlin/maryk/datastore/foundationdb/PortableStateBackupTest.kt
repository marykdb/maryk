package maryk.datastore.foundationdb

import maryk.datastore.test.assertDeletedStateAllocations
import maryk.datastore.test.StateAllocationRecord
import maryk.datastore.test.assertInterruptedStateRestoreKeepsCommittedPrefix

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.shared.DataStoreStateBackupChunk
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.DataStoreStateBackupWriter
import maryk.datastore.shared.backupState
import maryk.datastore.shared.restoreState
import maryk.datastore.test.assertStateCaptureClosesCleanly
import maryk.datastore.test.advancedStateBackupModels
import maryk.datastore.test.assertAdvancedStateMatches
import maryk.datastore.test.assertAdvancedStateRoundTrip
import maryk.datastore.test.assertStateBatchRollback
import maryk.datastore.test.stateBackupTestEncryptionProvider
import maryk.datastore.test.SerializedStateBackup
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private object StateReadBudgetRecord : RootDataModel<StateReadBudgetRecord>(minimumKeyScanByteRange = 0u) {
    val payload by string(1u)
}

class PortableStateBackupTest {
    @Test
    fun usesSmallerPagesWhenValidRecordsExceedTheRequestReadBudgetTogether() = runTest(timeout = 3.minutes) {
        val prefix = listOf("maryk", "test", "state-read-budget", Uuid.random().toString())
        val model = StateReadBudgetRecord
        val models = mapOf(1u to model)
        val source = FoundationDBDataStore.open(directoryPath = prefix + "source", dataModelsById = models,
            keepAllVersions = false, transactionConfiguration = FoundationDBTransactionConfiguration(),
            executionConfiguration = FoundationDBExecutionConfiguration(
                maxRecordReadBytes = 32 * 1024, maxRequestReadBytes = 64 * 1024,
            ))
        val target = FoundationDBDataStore.open(directoryPath = prefix + "target", dataModelsById = models, keepAllVersions = false)
        try {
            val payloads = List(19) { "$it " + "large record ".repeat(1500) }
            val values = payloads.map { model.create { payload with it } }
            source.execute(model.add(*values.toTypedArray())).statuses.forEach { assertIs<AddSuccess<StateReadBudgetRecord>>(it) }
            assertFailsWith<FoundationDBReadLimitExceededException> {
                source.execute(model.scan(limit = 16u, allowTableScan = true))
            }
            val archive = SerializedStateBackup(source)
            source.backupState(archive)
            assertEquals(payloads.size.toULong(), target.restoreState(archive).records)
            assertEquals(payloads.toSet(), target.execute(model.scan(allowTableScan = true)).values.map { it.values { payload } }.toSet())
        } finally {
            target.close()
            source.close()
        }
    }

    @Test
    fun interruptedArchiveRestoreKeepsExactlyTheVerifiedPrefix() = runTest {
        for (missingFooter in listOf(false, true)) {
            val target = FoundationDBDataStore.open(
                directoryPath = listOf("maryk", "test", "state-restore-prefix", Uuid.random().toString()),
                dataModelsById = mapOf(1u to StateAllocationRecord),
                keepAllVersions = false,
            )
            try {
                assertInterruptedStateRestoreKeepsCommittedPrefix(target, missingFooter)
            } finally {
                target.close()
            }
        }
    }

    @Test
    fun closeCancelsCapturesWithAndWithoutRegisteredModels() = runTest(timeout = 3.minutes) {
        for (models in listOf(mapOf(1u to SimpleMarykModel), emptyMap())) {
            val source = FoundationDBDataStore.open(directoryPath = listOf("maryk", "test", "state-close", Uuid.random().toString()),
                dataModelsById = models, keepAllVersions = false)
            try { assertStateCaptureClosesCleanly(source) }
            finally { source.close() }
        }
    }

    @Test
    fun complexArchiveAndRollbackSurviveReopening() = runTest(timeout = 3.minutes) {
        val prefix = listOf("maryk", "test", "state-complex", Uuid.random().toString())
        val source = FoundationDBDataStore.open(directoryPath = prefix + "source", dataModelsById = advancedStateBackupModels,
            keepAllVersions = true, fieldEncryptionProvider = stateBackupTestEncryptionProvider(1))
        var target = FoundationDBDataStore.open(directoryPath = prefix + "target", dataModelsById = advancedStateBackupModels,
            keepAllVersions = false, fieldEncryptionProvider = stateBackupTestEncryptionProvider(2))
        try {
            assertStateBatchRollback(target)
            val expected = assertAdvancedStateRoundTrip(source, target)
            target.close()
            target = FoundationDBDataStore.open(directoryPath = prefix + "target", dataModelsById = advancedStateBackupModels,
                keepAllVersions = false, fieldEncryptionProvider = stateBackupTestEncryptionProvider(2))
            assertAdvancedStateMatches(target, expected)
            assertDeletedStateAllocations(target)
        } finally { source.close(); target.close() }
    }

    @Test
    fun quiescentCaptureCanOutliveTheNativeSnapshotWindow() = runTest(timeout = 3.minutes) {
        val source = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "state-expiry", Uuid.random().toString()),
            dataModelsById = mapOf(1u to SimpleMarykModel),
            keepAllVersions = false,
        )
        try {
            source.execute(SimpleMarykModel.add(
                SimpleMarykModel.create { value with "ha expiry one" },
                SimpleMarykModel.create { value with "ha expiry two" },
            ))
            val archive = SerializedStateBackup(source)
            var delayed = false
            source.backupState(object : DataStoreStateBackupWriter by archive {
                    override suspend fun write(chunk: DataStoreStateBackupChunk) {
                        archive.write(chunk)
                        if (!delayed) {
                            delayed = true
                            withContext(Dispatchers.Default) { delay(4200) }
                        }
                    }
                }, DataStoreStateBackupOptions(batchSize = 1u))
            assertEquals(true, archive.completed)
            assertEquals(2, source.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        } finally { source.close() }
    }

    @Test
    fun aWriteAfterTheFinalPagePreventsArchivePublication() = runTest(timeout = 3.minutes) {
        val path = listOf("maryk", "test", "state-revision", Uuid.random().toString())
        val source = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to SimpleMarykModel))
        val peer = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to SimpleMarykModel))
        try {
            assertIs<AddSuccess<SimpleMarykModel>>(source.execute(SimpleMarykModel.add(
                SimpleMarykModel.create { value with "ha before" },
            )).statuses.single())
            val archive = SerializedStateBackup(source)
            assertFailsWith<FoundationDBStateBackupChangedException> {
                source.backupState(object : DataStoreStateBackupWriter by archive {
                    override suspend fun write(chunk: DataStoreStateBackupChunk) {
                        archive.write(chunk)
                        assertIs<AddSuccess<SimpleMarykModel>>(peer.execute(SimpleMarykModel.add(
                            SimpleMarykModel.create { value with "ha concurrent" },
                        )).statuses.single())
                    }
                })
            }
            assertFalse(archive.completed)
            assertEquals(2, source.execute(SimpleMarykModel.scan(allowTableScan = true)).values.size)
        } finally { source.close(); peer.close() }
    }
}
