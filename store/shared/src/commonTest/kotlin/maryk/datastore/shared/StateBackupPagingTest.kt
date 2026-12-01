package maryk.datastore.shared

import kotlinx.coroutines.test.runTest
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
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.AtomicResponse
import maryk.core.values.Values
import maryk.datastore.shared.updates.ProcessUpdateActorTest.TestDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private object StateBackupPagingRecord : RootDataModel<StateBackupPagingRecord>(
    keyDefinition = { StateBackupPagingRecord.id.ref() },
) {
    val id by number(1u, type = UInt32, final = true)
    val payload by string(2u)
}

class StateBackupPagingTest {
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
