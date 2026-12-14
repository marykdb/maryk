package maryk.datastore.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicCapabilities
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.resolveCursor
import maryk.core.query.requests.scan
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.AtomicResponse
import maryk.core.values.Values
import maryk.datastore.shared.updates.ProcessUpdateActorTest.TestDataStore
import maryk.lib.bytes.combineToByteArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object StateBackupPagingRecord : RootDataModel<StateBackupPagingRecord>(
    keyDefinition = { StateBackupPagingRecord.id.ref() },
) {
    val id by number(1u, type = UInt32, final = true)
    val payload by string(2u)
}

private object StateBackupEmptyRecord : RootDataModel<StateBackupEmptyRecord>()

class StateBackupPagingTest {
    @Test
    fun backupScansEnforceTheRequestedHistoryAndDeletionBoundary() {
        val model: IsRootDataModel = StateBackupPagingRecord
        val query = model.scan(toVersion = 2uL, filterSoftDeleted = true)
        @Suppress("UNCHECKED_CAST")
        val values = StateBackupPagingRecord.create {
            id with 1u
            payload with "at cutoff"
        } as Values<IsRootDataModel>
        val record = ValuesWithMetaData(model.key(values), values, 1uL, 2uL, false)
        query.verifyBackupPage(ValuesResponse(model, listOf(record)))
        for (invalid in listOf(record.copy(firstVersion = 3uL), record.copy(lastVersion = 3uL), record.copy(isDeleted = true))) {
            assertFailsWith<RequestException> { query.verifyBackupPage(ValuesResponse(model, listOf(invalid))) }
        }
    }

    @Test
    fun cannotPublishWhileAnArchiveWriteIsSuspended() = runTest {
        val model = StateBackupPagingRecord
        val models = mapOf(1u to model)
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val frames = mutableListOf<ByteArray>()
        var published: ByteArray? = null
        val writer = StateBackupArchiveWriter(
            models,
            writeBytes = { frames += it },
            publish = { published = combineToByteArray(*frames.toTypedArray()) },
            beforeChunk = {
                entered.complete(Unit)
                resume.await()
            },
            beforeComplete = {},
        )
        val name = model.Meta.name
        writer.begin(DataStoreStateBackupManifest(listOf(name), mapOf(name to model.Meta.version.major)))
        @Suppress("UNCHECKED_CAST")
        val values = model.create {
            id with 1u
            payload with "pending"
        } as Values<IsRootDataModel>
        val record = ValuesWithMetaData(model.key(values), values, 1uL, 1uL, false)
        val writing = async { writer.write(DataStoreStateBackupChunk(name, listOf(record))) }
        entered.await()
        try {
            assertFailsWith<IllegalStateException> { writer.complete() }
            assertNull(published)
        } finally {
            resume.complete(Unit)
        }
        writing.await()
        writer.complete()

        val archive = checkNotNull(published)
        var offset = 0
        val reader = openStateBackupArchive(models) { count ->
            val end = minOf(archive.size, offset + minOf(count, 3))
            archive.copyOfRange(offset, end).also { offset = end }
        }
        val restored = mutableListOf<ValuesWithMetaData<IsRootDataModel>>()
        reader.read { restored += it.records }
        assertEquals(listOf(record), restored)
        assertFailsWith<IllegalStateException> { reader.read { error("Reader has already finished") } }
    }

    @Test
    fun readerManifestCannotChangeTheValidatedModelOrder() = runTest {
        val model = StateBackupPagingRecord
        val empty = StateBackupEmptyRecord
        val models = mapOf(1u to model, 2u to empty)
        val names = listOf(empty.Meta.name, model.Meta.name)
        val versions = models.values.associate { it.Meta.name to it.Meta.version.major }
        val frames = mutableListOf<ByteArray>()
        val writer = StateBackupArchiveWriter(models, { frames += it }, {})
        writer.begin(DataStoreStateBackupManifest(names, versions))
        @Suppress("UNCHECKED_CAST")
        val values = model.create {
            id with 5u
            payload with "manifest row"
        } as Values<IsRootDataModel>
        val record = ValuesWithMetaData(model.key(values), values, 1uL, 1uL, false)
        writer.write(DataStoreStateBackupChunk(model.Meta.name, listOf(record)))
        writer.complete()

        val archive = combineToByteArray(*frames.toTypedArray())
        var offset = 0
        val reader = openStateBackupArchive(models) { count ->
            val end = minOf(archive.size, offset + count)
            archive.copyOfRange(offset, end).also { offset = end }
        }
        val inspected = reader.manifest
        (inspected.modelNames as MutableList).clear()
        (inspected.modelMajorVersions as MutableMap).clear()

        assertEquals(DataStoreStateBackupManifest(names, versions), reader.manifest)
        val restored = mutableListOf<ValuesWithMetaData<IsRootDataModel>>()
        reader.read { restored += it.records }
        assertEquals(listOf(record), restored)
    }

    @Test
    fun keepsReadPagesSmallAndPacksOutputAcrossPages() = runTest {
        val model = StateBackupPagingRecord
        val large = "physical storage row".repeat(600)
        val source = List(56) { index ->
            @Suppress("UNCHECKED_CAST")
            val values = model.create {
                id with index.toUInt()
                payload with if (index in 40..43) large else "small-$index"
            } as Values<IsRootDataModel>
            ValuesWithMetaData(model.key(values), values, 1uL, 1uL, false)
        }
        val store = object : IsDataStore by TestDataStore, AtomicDataStore {
            override val dataModelsById = mapOf(1u to model)
            override val supportsAtomicRequests = true
            override val atomicCapabilities = AtomicCapabilities()
            override suspend fun executeAtomic(request: AtomicRequest): AtomicResponse = error("The capture does not mutate the source")
        }
        val chunks = mutableListOf<DataStoreStateBackupChunk>()
        val limits = mutableListOf<UInt>()
        val writer = object : DataStoreStateBackupWriter {
            override suspend fun begin(manifest: DataStoreStateBackupManifest) = Unit
            override suspend fun write(chunk: DataStoreStateBackupChunk) { chunks += chunk }
            override suspend fun complete() = Unit
        }
        store.captureStateBackup(
            StateBackupRequest(model, writer, DataStoreStateBackupOptions(batchSize = 100u, maxChunkBytes = 20 * 1024), null),
            scan = { request ->
                limits += request.limit
                val after = request.resolveCursor()?.key
                val page = source.asSequence().filter { after == null || it.key > after }.take(request.limit.toInt()).toList()
                ValuesResponse(model, page, nextCursor = page.lastOrNull()?.takeIf { it != source.last() }
                    ?.let { request.createCursor(it.key, null) })
            },
            readAllocations = { _, _ -> error("Model has no allocation metadata") },
            validateSnapshot = {},
        )

        assertTrue(limits.all { it <= 16u })
        assertEquals(1u, limits.last())
        assertEquals(41, chunks.first().records.size)
        assertEquals(source, chunks.flatMap { it.records })
    }
}
