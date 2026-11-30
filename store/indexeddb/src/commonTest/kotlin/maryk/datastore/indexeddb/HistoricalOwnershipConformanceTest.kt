package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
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
import maryk.datastore.indexeddb.processors.createHistoricVersionedRowKey
import maryk.datastore.indexeddb.processors.createUniqueRowKey
import maryk.datastore.indexeddb.processors.readHistoricUniqueKey
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupReader
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.datastore.test.HistoricalOwner
import maryk.datastore.test.assertExplicitKeyAndReferenceMigration
import maryk.datastore.test.HistoricalOwnershipConformance
import maryk.datastore.test.historicalOwnershipModels
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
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

    @Test
    fun erasingReplacementClosesSameRevisionTransferAndPortableRestoreRepairsOlderStore() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val suffix = Random.nextInt()
        val source = IndexedDbDataStore.open("historic-owner-release-source-$suffix", historicalOwnershipModels, keepAllVersions = true)
        val target = IndexedDbDataStore.open("historic-owner-release-target-$suffix", historicalOwnershipModels, keepAllVersions = true)
        val previous = Key<HistoricalOwner>(ByteArray(16) { 1 })
        val replacement = Key<HistoricalOwner>(ByteArray(16) { 2 })
        val later = Key<HistoricalOwner>(ByteArray(16) { 3 })
        val codeReference = HistoricalOwner.code.ref()
        val uniqueKey = historicalCodeKey("shared")

        suspend fun add(key: Key<HistoricalOwner>, version: ULong) {
            val values = HistoricalOwner.create {
                code with "shared"
                body with "body"
            }
            val result = source.processUpdate(UpdateResponse(HistoricalOwner, AdditionUpdate(key, version, version, 0, false, values)))
            assertIs<AddSuccess<HistoricalOwner>>(assertIs<AddResponse<HistoricalOwner>>(result.result).statuses.single())
        }

        suspend fun changeCode(key: Key<HistoricalOwner>, version: ULong, value: String) {
            val result = source.processUpdate(UpdateResponse(HistoricalOwner, ChangeUpdate(
                key, version, 0, listOf(Change(codeReference with value)),
            )))
            assertIs<ChangeSuccess<HistoricalOwner>>(assertIs<ChangeResponse<HistoricalOwner>>(result.result).statuses.single())
        }

        suspend fun assertOwner(store: IndexedDbDataStore, version: ULong, expected: Key<HistoricalOwner>?) {
            val primary = store.execute(HistoricalOwner.get(previous, replacement, later, toVersion = version))
            assertEquals(listOfNotNull(expected), primary.values.filter { it.values[codeReference] == "shared" }.map { it.key })
            assertContentEquals(expected?.bytes, store.byteStore.readHistoricUniqueKey("hu:1", uniqueKey, version, previous.size))
            val scan = store.execute(HistoricalOwner.scan(where = Equals(codeReference with "shared"), toVersion = version))
            assertEquals(listOfNotNull(expected), scan.values.map { it.key })
        }

        try {
            add(previous, 10uL)
            changeCode(previous, 20uL, "other")
            add(replacement, 20uL)
            assertOwner(source, 19uL, previous)
            assertOwner(source, 20uL, replacement)

            val erase = source.processUpdate(UpdateResponse(HistoricalOwner, RemovalUpdate(replacement, 30uL, HardDelete)))
            assertIs<DeleteSuccess<HistoricalOwner>>(assertIs<DeleteResponse<HistoricalOwner>>(erase.result).statuses.single())
            assertOwner(source, 19uL, previous)
            assertOwner(source, 20uL, null)
            assertOwner(source, 30uL, null)
            add(later, 40uL)
            assertOwner(source, 39uL, null)
            assertOwner(source, 40uL, later)
            changeCode(later, 42uL, "different")
            assertOwner(source, 42uL, null)
            add(replacement, 45uL)
            assertOwner(source, 44uL, null)
            assertOwner(source, 45uL, replacement)

            // Reproduce the derived-row state left by erasure in an older current-format store.
            source.byteStore.delete("hu:1", createHistoricVersionedRowKey(uniqueKey, 20uL))
            assertContentEquals(previous.bytes, source.byteStore.readHistoricUniqueKey("hu:1", uniqueKey, 20uL, previous.size))
            val archive = HistoricalOwnershipBackup()
            source.backup(archive)
            target.restore(archive)
            assertOwner(target, 19uL, previous)
            assertOwner(target, 20uL, null)
            assertOwner(target, 39uL, null)
            assertOwner(target, 40uL, later)
            assertOwner(target, 42uL, null)
            assertOwner(target, 45uL, replacement)
            val erasePrevious = target.processUpdate(UpdateResponse(HistoricalOwner, RemovalUpdate(previous, 50uL, HardDelete)))
            assertIs<DeleteSuccess<HistoricalOwner>>(assertIs<DeleteResponse<HistoricalOwner>>(erasePrevious.result).statuses.single())
            assertEquals(null, target.byteStore.get("hu:1", createHistoricVersionedRowKey(uniqueKey, 20uL)))
            assertOwner(target, 19uL, null)
            assertOwner(target, 20uL, null)
            assertOwner(target, 40uL, later)
            assertOwner(target, 45uL, replacement)
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun softDeleteReleasesHistoricalClaimButRetainsDeletedPrimaryValue() = runTest(timeout = 3.minutes) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("historic-owner-soft-delete-${Random.nextInt()}", historicalOwnershipModels, keepAllVersions = true)
        val codeReference = HistoricalOwner.code.ref()
        val uniqueKey = historicalCodeKey("shared")
        try {
            val add = assertIs<AddSuccess<HistoricalOwner>>(store.execute(HistoricalOwner.add(
                HistoricalOwner.create {
                    code with "shared"
                    body with "body"
                },
            )).statuses.single())
            val delete = assertIs<DeleteSuccess<HistoricalOwner>>(
                store.execute(HistoricalOwner.delete(add.key)).statuses.single(),
            )
            assertContentEquals(add.key.bytes, store.byteStore.readHistoricUniqueKey("hu:1", uniqueKey, add.version, add.key.size))
            assertEquals(null, store.byteStore.readHistoricUniqueKey("hu:1", uniqueKey, delete.version, add.key.size))
            assertContentEquals(byteArrayOf(), store.byteStore.get("hu:1", createHistoricVersionedRowKey(uniqueKey, delete.version)))
            val scan = store.execute(HistoricalOwner.scan(
                where = Equals(codeReference with "shared"), toVersion = delete.version, filterSoftDeleted = false, allowTableScan = true,
            ))
            assertEquals(listOf(add.key), scan.values.map { it.key })
            assertTrue(scan.values.single().isDeleted)
            val activeScan = store.execute(HistoricalOwner.scan(where = Equals(codeReference with "shared"), toVersion = delete.version))
            assertEquals(emptyList(), activeScan.values)

            val restore = assertIs<ChangeSuccess<HistoricalOwner>>(store.execute(HistoricalOwner.change(
                add.key.change(ObjectSoftDeleteChange(false)),
            )).statuses.single())
            assertContentEquals(add.key.bytes, store.byteStore.readHistoricUniqueKey("hu:1", uniqueKey, restore.version, add.key.size))
        } finally {
            store.close()
        }
    }

    private fun historicalCodeKey(code: String): ByteArray = createUniqueRowKey(
        HistoricalOwner.code.ref().toStorageByteArray(),
        HistoricalOwner.code.definition.toStorageBytes(code, TypeIndicator.NoTypeIndicator.byte),
    )
}

private class HistoricalOwnershipBackup : DataStoreBackupWriter, DataStoreBackupReader {
    override lateinit var manifest: DataStoreBackupManifest
        private set
    private val chunks = mutableListOf<DataStoreBackupChunk>()

    override suspend fun begin(manifest: DataStoreBackupManifest) {
        this.manifest = manifest
    }

    override suspend fun write(chunk: DataStoreBackupChunk) {
        chunks += chunk
    }

    override suspend fun read(consumer: suspend (DataStoreBackupChunk) -> Unit) {
        chunks.forEach { consumer(it) }
    }

    override suspend fun complete() = Unit
}
