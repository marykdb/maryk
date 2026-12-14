package maryk.datastore.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.ChangesResponse
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.ProcessResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

private object BackupHistoryModel : RootDataModel<BackupHistoryModel>() {
    val dense by string(1u)
    val sparse by string(2u)
}

class DataStoreBackupHistoryTest {
    @Test
    fun concurrentOrFailedConsumptionStopsFurtherChunksEvenWhenCaught() = runTest {
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val accepted = mutableListOf<Int>()
        lateinit var rejected: RequestException
        val failure = assertFailsWith<RequestException> {
            readBackupChunks<Int>(read = { consumer ->
                coroutineScope {
                    launch { consumer(1) }
                    entered.await()
                    rejected = assertFailsWith<RequestException> { consumer(2) }
                    resume.complete(Unit)
                }
                assertSame(rejected, assertFailsWith<RequestException> { consumer(3) })
            }) { chunk ->
                accepted += chunk
                entered.complete(Unit)
                resume.await()
            }
        }
        assertSame(rejected, failure)
        assertEquals(listOf(1), accepted)
    }

    @Test
    fun scanAndHistoryMustIdentifyTheSameRecordLifetime() = runTest {
        assertSourceRejected(QualifierPagedHistoryStore(scanRecords = { listOf(it.copy(firstVersion = 2uL)) }))
    }

    @Test
    fun duplicateScannedKeysCannotPublishAnIncompleteBackup() = runTest {
        assertSourceRejected(QualifierPagedHistoryStore(scanRecords = { listOf(it, it) }))
    }

    @Test
    fun creationReadMustMatchTheHistoryIdentityAndVersion() = runTest {
        val corruptions: List<(ValuesWithMetaData<BackupHistoryModel>) -> ValuesWithMetaData<BackupHistoryModel>> = listOf(
            { it.copy(key = BackupHistoryModel.key(ByteArray(16) { 1 })) },
            { it.copy(firstVersion = 2uL) },
            { it.copy(lastVersion = 2uL) },
        )
        for (corrupt in corruptions) {
            assertSourceRejected(QualifierPagedHistoryStore(creationRead = corrupt))
        }
    }

    @Test
    fun duplicateHistoryVersionsCannotDiscardAChangeBeforeValidation() = runTest {
        assertSourceRejected(QualifierPagedHistoryStore(historyPage = { changes, _ ->
            (changes + VersionedChanges(2003uL, listOf(Change(BackupHistoryModel.ref { dense } with "conflicting"))))
                .sortedBy { it.version }
        }))
    }

    @Test
    fun aHistoryVersionRepeatedAcrossPagesMustHaveTheSameChanges() = runTest {
        assertSourceRejected(QualifierPagedHistoryStore(historyPage = { changes, toVersion ->
            if (toVersion >= 2003uL) changes else changes.map { change ->
                if (change.version == toVersion) VersionedChanges(toVersion,
                    listOf(Change(BackupHistoryModel.ref { dense } with "changed between pages"))) else change
            }
        }))
    }

    @Test
    fun eachWideHistoryPageMustStillContainItsStartingRevision() = runTest {
        assertSourceRejected(QualifierPagedHistoryStore(historyPage = { changes, toVersion ->
            if (toVersion >= 2003uL) changes else changes.filterNot { it.version == toVersion }
        }))
    }

    @Test
    fun historyByteLimitRejectsARecordBeforeWritingAChunk() = runTest {
        val source = QualifierPagedHistoryStore()
        var written = 0
        var completed = false
        val writer = object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) { written++ }
            override suspend fun complete() { completed = true }
        }
        val failure = assertFailsWith<RequestException> {
            source.backup(writer, snapshotVersion = 3000uL, batchSize = 100u,
                maxHistoryVersionsPerRecord = DEFAULT_HISTORY_VERSIONS_PER_RECORD, maxHistoryBytesPerRecord = 128)
        }
        assertEquals(0, written)
        assertFalse(completed)
        assertTrue(failure.message.orEmpty().contains("configured byte limit of 128"))
    }

    @Test
    fun olderPartialVersionsCanGainDenseFieldsOnALaterPage() = runTest {
        val records = mutableListOf<DataObjectVersionedChange<IsRootDataModel>>()
        QualifierPagedHistoryStore(sparseVersion = 3uL).backup(object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) { records += chunk.records }
            override suspend fun complete() = Unit
        }, snapshotVersion = 3000uL)
        assertEquals(listOf(1uL) + (3uL..2003uL).toList(), records.single().changes.map { it.version })
        assertEquals(setOf("dense-3", "sparse-3"), records.single().changes.first { it.version == 3uL }
            .changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }.map { it.value }.toSet())
    }

    @Test
    fun terminalReplayWatermarkCanBeRecoveredFromMatchingSourceState() = runTest {
        val records = mutableListOf<DataObjectVersionedChange<IsRootDataModel>>()
        QualifierPagedHistoryStore(headVersion = 2500uL).backup(object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) { records += chunk.records }
            override suspend fun complete() = Unit
        }, snapshotVersion = 3000uL)
        assertEquals(VersionedChanges(2500uL, emptyList()), records.single().changes.last())
    }

    @Test
    fun aMissingValueMutationCannotBeExportedAsAReplayWatermark() = runTest {
        assertSourceRejected(QualifierPagedHistoryStore(headVersion = 2500uL, headValue = "unrecorded change"))
    }

    @Test
    fun matchingTerminalVersionDoesNotProveMatchingValues() = runTest {
        assertSourceRejected(QualifierPagedHistoryStore(historyPage = { changes, _ ->
            changes.map { if (it.version == 2003uL) VersionedChanges(it.version, emptyList()) else it }
        }))
    }

    private suspend fun assertSourceRejected(source: IsDataStore) {
        var completed = false
        var written = 0
        val writer = object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) { written++ }
            override suspend fun complete() { completed = true }
        }
        assertFailsWith<RequestException> { source.backup(writer, snapshotVersion = 3000uL) }
        assertEquals(0, written)
        assertFalse(completed)
    }

    @Test
    fun historyAtTheExclusiveSnapshotBoundaryCannotBePublished() = runTest {
        var completed = false
        val writer = object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) = Unit
            override suspend fun complete() { completed = true }
        }
        assertFailsWith<RequestException> {
            QualifierPagedHistoryStore(historyPage = { changes, _ ->
                changes + VersionedChanges(2003uL, listOf(Change(BackupHistoryModel.ref { dense } with "outside requested range")))
            }).backup(writer, snapshotVersion = 2003uL)
        }
        assertFalse(completed)
    }

    @Test
    fun scannedRecordWithoutCreationHistoryCannotPublishAnIncompleteBackup() = runTest {
        var completed = false
        val writer = object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) = Unit
            override suspend fun complete() { completed = true }
        }
        assertFailsWith<RequestException> {
            QualifierPagedHistoryStore(omitHistory = true).backup(writer, snapshotVersion = 3000uL)
        }
        assertFalse(completed)
    }

    @Test
    fun sparseOldChangesCannotSkipOlderPagesOfAnotherProperty() = runTest {
        val source = QualifierPagedHistoryStore()
        val records = mutableListOf<DataObjectVersionedChange<IsRootDataModel>>()
        val writer = object : DataStoreBackupWriter {
            override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreBackupChunk) { records += chunk.records }
            override suspend fun complete() = Unit
        }
        source.backup(writer, snapshotVersion = 3000uL)
        assertEquals((1uL..2003uL).toList(), records.single().changes.map { it.version })
        assertEquals("dense-3", records.single().changes.first { it.version == 3uL }
            .changes.filterIsInstance<Change>().single().referenceValuePairs.single().value)
    }
}

/** Models the persistent engines' independent maxVersions cap for each qualifier. */
private class QualifierPagedHistoryStore(
    private val omitHistory: Boolean = false,
    sparseVersion: ULong = 2uL,
    private val headVersion: ULong = 2003uL,
    private val headValue: String = "dense-2003",
    private val scanRecords: (ValuesWithMetaData<BackupHistoryModel>) -> List<ValuesWithMetaData<BackupHistoryModel>> = { listOf(it) },
    private val creationRead: (ValuesWithMetaData<BackupHistoryModel>) -> ValuesWithMetaData<BackupHistoryModel> = { it },
    private val historyPage: (List<VersionedChanges>, ULong) -> List<VersionedChanges> = { changes, _ -> changes },
) : IsDataStore {
    override val dataModelsById = mapOf(1u to BackupHistoryModel)
    override val dataModelIdsByString = mapOf(BackupHistoryModel.Meta.name to 1u)
    override val keepAllVersions = true
    override val keepUpdateHistoryIndex = false
    override val supportsFuzzyQualifierFiltering = false
    override val supportsSubReferenceFiltering = false
    private val key = BackupHistoryModel.key(ByteArray(16))
    private val creationValues = BackupHistoryModel.create { dense with "dense-1"; sparse with "sparse-1" }
    private val latestValues = BackupHistoryModel.create { dense with "dense-2003"; sparse with "sparse-$sparseVersion" }
    private val headValues = BackupHistoryModel.create { dense with headValue; sparse with "sparse-$sparseVersion" }
    private val creation = VersionedChanges(1uL, listOf(ObjectCreate, Change(
        BackupHistoryModel.ref { dense } with "dense-1", BackupHistoryModel.ref { sparse } with "sparse-1",
    )))
    private val denseChanges = (3uL..2003uL).map { version ->
        VersionedChanges(version, listOf(Change(BackupHistoryModel.ref { dense } with "dense-$version")))
    }
    private val sparseChanges = listOf(VersionedChanges(sparseVersion,
        listOf(Change(BackupHistoryModel.ref { sparse } with "sparse-$sparseVersion"))))

    @Suppress("UNCHECKED_CAST")
    override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP =
        when (request) {
            is ScanRequest<*> -> ValuesResponse(BackupHistoryModel,
                scanRecords(ValuesWithMetaData(key, creationValues, 1uL, 2003uL, false)))
            is GetRequest<*> -> ValuesResponse(BackupHistoryModel,
                listOf(when (request.toVersion) {
                    null -> ValuesWithMetaData(key, headValues, 1uL, headVersion, false)
                    1uL -> creationRead(ValuesWithMetaData(key, creationValues, 1uL, 1uL, false))
                    2003uL -> ValuesWithMetaData(key, latestValues, 1uL, 2003uL, false)
                    else -> error("Unexpected backup version")
                }))
            is GetChangesRequest<*> -> {
                val toVersion = request.toVersion ?: ULong.MAX_VALUE
                val changes = listOf(creation) + listOf(denseChanges, sparseChanges).flatMap { history ->
                    history.filter { it.version <= toVersion }.takeLast(request.maxVersions.toInt())
                }
                val merged = changes.groupBy { it.version }.map { (version, versions) ->
                    VersionedChanges(version, versions.flatMap { it.changes })
                }.sortedBy { it.version }
                ChangesResponse(BackupHistoryModel, if (omitHistory) emptyList() else listOf(DataObjectVersionedChange(key,
                    changes = historyPage(merged, toVersion))))
            }
            else -> error("Unexpected backup request")
        } as RP

    override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(request: RQ): Flow<IsUpdateResponse<DM>> = error("Unexpected flow")
    override suspend fun <DM : IsRootDataModel> processUpdate(updateResponse: UpdateResponse<DM>): ProcessResponse<DM> = error("Unexpected update")
    override suspend fun close() = Unit
    override suspend fun closeAllListeners() = Unit
}
