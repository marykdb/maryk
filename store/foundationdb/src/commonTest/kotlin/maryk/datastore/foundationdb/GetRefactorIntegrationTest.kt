package maryk.datastore.foundationdb

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.metric.Average
import maryk.core.aggregations.metric.Stats
import maryk.core.aggregations.metric.Sum
import maryk.core.aggregations.metric.SumResponse
import maryk.core.aggregations.metric.ValueCount
import maryk.core.aggregations.metric.ValueCountResponse
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.ValueIn
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.foundationdb.processors.processGetRequest
import maryk.datastore.shared.Cache
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.encryption.ContextualFieldEncryptionProvider
import maryk.datastore.shared.encryption.FieldEncryptionContext
import maryk.foundationdb.FDBException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.uuid.Uuid

private object RefactorRecord : RootDataModel<RefactorRecord>(
    indexes = { listOf(RefactorRecord.title.ref(), RefactorRecord.ref { tags.any() }) },
) {
    val title by string(1u)
    val entries by list(2u, valueDefinition = StringDefinition())
    val amount by number(3u, type = SInt32, sensitive = true)
    val tags by set(4u, required = false, valueDefinition = StringDefinition())
}

private class CountingRefactorProvider : ContextualFieldEncryptionProvider {
    val decryptions = atomic(0)
    override suspend fun encrypt(value: ByteArray, offset: Int, length: Int) = transform(value, offset, length)
    override suspend fun decrypt(value: ByteArray, offset: Int, length: Int) = transform(value, offset, length)
    override suspend fun encrypt(context: FieldEncryptionContext, value: ByteArray, offset: Int, length: Int) =
        transform(value, offset, length)

    override suspend fun decrypt(context: FieldEncryptionContext, value: ByteArray, offset: Int, length: Int): ByteArray {
        assertEquals(1u, context.modelId)
        assertContentEquals(RefactorRecord.amount.ref().toStorageByteArray(), context.reference)
        decryptions.incrementAndGet()
        return transform(value, offset, length)
    }

    private fun transform(value: ByteArray, offset: Int, length: Int) =
        ByteArray(length) { index -> (value[offset + index].toInt() xor 0x5a).toByte() }
}

class GetRefactorIntegrationTest {
    @Test
    fun narrowReadsRetainOrderAndDuplicatesAcrossWindowBoundaries() = runBoundedIntegrationTest {
        val provider = CountingRefactorProvider()
        val store = openStore(provider)
        try {
            val rows = (1..67).map { number ->
                RefactorRecord.create {
                    title with "item-$number"
                    entries with listOf("entry")
                    amount with number
                }
            }
            val keys = store.execute(RefactorRecord.add(*rows.toTypedArray())).statuses.map {
                assertIs<AddSuccess<RefactorRecord>>(it).key
            }
            val requested = keys.reversed() + keys.take(3)
            provider.decryptions.value = 0
            val result = store.unpooled(RefactorRecord.get(*requested.toTypedArray(),
                select = RefactorRecord.graph { listOf(title) }))
            assertEquals(requested, result.values.map { it.key })
            assertEquals(0, provider.decryptions.value)
        } finally { store.close() }
    }

    @Test
    fun historicalFanOutFiltersConsecutiveEntriesForOneRecordOnce() = runBoundedIntegrationTest {
        val provider = CountingRefactorProvider()
        val store = openStore(provider)
        try {
            val manyTags = (1..80).map { "tag-$it" }.toSet()
            val rows = listOf(setOf("a"), manyTags, setOf("z")).mapIndexed { index, terms ->
                RefactorRecord.create {
                    title with "row-$index"
                    entries with emptyList()
                    amount with if (index == 1) 2 else 1
                    tags with terms
                }
            }
            val added = store.execute(RefactorRecord.add(*rows.toTypedArray()))
            val version = added.statuses.maxOf { assertIs<AddSuccess<RefactorRecord>>(it).version }
            val ref = RefactorRecord.ref { tags.any() }
            for (descending in listOf(false, true)) {
                for (value in listOf(1, 2)) {
                    provider.decryptions.value = 0
                    val response = store.execute(RefactorRecord.scan(
                        order = if (descending) ref.descending() else ref.ascending(),
                        where = Equals(RefactorRecord.amount.ref() with value),
                        toVersion = version,
                        select = RefactorRecord.graph { listOf(title) },
                    ))
                    val expected = if (value == 1) listOf("row-0", "row-2") else listOf("row-1")
                    assertEquals(if (descending) expected.reversed() else expected, response.values.map { it.values { title } })
                    assertEquals(3, provider.decryptions.value)
                }
            }
        } finally { store.close() }
    }

    @Test
    fun historicalIndexPagesStopFilteringAtTheLimitInBothDirections() = runBoundedIntegrationTest {
        val provider = CountingRefactorProvider()
        val store = openStore(provider)
        try {
            val titles = ('a'..'h').map { it.toString() }
            val rows = titles.map { name ->
                RefactorRecord.create { title with name; entries with emptyList(); amount with 1 }
            }
            val added = store.execute(RefactorRecord.add(*rows.toTypedArray()))
            val version = added.statuses.maxOf { assertIs<AddSuccess<RefactorRecord>>(it).version }
            val ref = RefactorRecord.title.ref()
            val where = And(ValueIn(ref with titles.toSet()), Equals(RefactorRecord.amount.ref() with 1))
            for ((order, expected) in listOf(ref.ascending() to titles.first(), ref.descending() to titles.last())) {
                provider.decryptions.value = 0
                val response = store.execute(RefactorRecord.scan(
                    where = where, order = order, toVersion = version,
                    select = RefactorRecord.graph { listOf(title) }, limit = 1u,
                ))
                assertEquals(expected, response.values.single().values { title })
                assertEquals(1, provider.decryptions.value, "Only the first matching record needs its filter evaluated")
            }
        } finally { store.close() }
    }

    @Test
    fun metricReuseCrossesWindowsWithoutExposingFieldsOrLosingDuplicateContributions() = runBoundedIntegrationTest {
        val provider = CountingRefactorProvider()
        val store = openStore(provider)
        try {
            var historical = 0uL
            val keys = (1..4).map { amount ->
                val status = assertIs<AddSuccess<RefactorRecord>>(store.execute(RefactorRecord.add(RefactorRecord.create {
                    title with "record"; entries with listOf("entry"); RefactorRecord.amount with amount
                })).statuses.single())
                historical = maxOf(historical, status.version)
                status.key
            }
            val requested = Array(24) { keys[it % 4] }
            val metrics = Aggregations(
                "sum" to Sum(RefactorRecord.amount.ref()), "average" to Average(RefactorRecord.amount.ref()),
                "stats" to Stats(RefactorRecord.amount.ref()), "count" to ValueCount(RefactorRecord.amount.ref()),
            )
            for (version in listOf(null, historical)) {
                provider.decryptions.value = 0
                val response = store.unpooled(RefactorRecord.get(*requested,
                    select = RefactorRecord.graph { listOf(title) }, aggregations = metrics, toVersion = version))
                assertEquals(requested.toList(), response.values.map { it.key })
                assertEquals(60, assertIs<SumResponse<*>>(response.aggregations!!.namedAggregations["sum"]).value)
                assertEquals(24uL, assertIs<ValueCountResponse<*>>(response.aggregations!!.namedAggregations["count"]).value)
                response.values.forEach { assertNull(it.values { amount }); assertNull(it.values { entries }) }
                assertEquals(24, provider.decryptions.value, "Each logical row fetches the repeated metric dependency once")
            }
            provider.decryptions.value = 0
            val selected = store.unpooled(RefactorRecord.get(*requested,
                select = RefactorRecord.graph { listOf(title, amount) }, aggregations = metrics))
            assertEquals(60, assertIs<SumResponse<*>>(selected.aggregations!!.namedAggregations["sum"]).value)
            assertEquals(4, provider.decryptions.value, "Selected scalar rows use the existing whole-record reuse")
        } finally { store.close() }
    }

    @Test
    fun largeGraphReuseRetainsOwnershipAndFilteredHistoricalAndOversizedFallbacks() = runBoundedIntegrationTest {
        val provider = CountingRefactorProvider()
        val store = openStore(provider)
        try {
            for (size in listOf(8192, 17000)) {
                val status = assertIs<AddSuccess<RefactorRecord>>(phase("create $size entries") { store.execute(RefactorRecord.add(RefactorRecord.create {
                    title with "record"; entries with List(size) { "entry-$it" }; amount with 7
                })).statuses.single() })
                // Reuse must cross an eight-key window; fallback only needs two
                // independently decoded responses to prove its ownership contract.
                // Repeating a rejected 17k-node graph sixteen times makes this
                // correctness test depend on the runner's native transaction speed.
                val repeated = Array(if (size == 8192) 16 else 2) { status.key }
                provider.decryptions.value = 0
                val current = phase("current $size entries") { store.unpooled(RefactorRecord.get(*repeated)) }
                assertEquals(repeated.size, current.values.size)
                assertEquals(if (size == 8192) 1 else repeated.size, provider.decryptions.value)
                @Suppress("UNCHECKED_CAST")
                (current.values[0].values { entries } as MutableList<String>)[0] = "changed"
                assertEquals("entry-0", current.values[1].values { entries }!!.first())
                assertEquals("entry-0", store.execute(RefactorRecord.get(status.key)).values.single().values { entries }!!.first())
                if (size == 8192) {
                    val fallbackKeys = arrayOf(status.key, status.key)
                    provider.decryptions.value = 0
                    val filtered = phase("filtered $size entries") {
                        store.unpooled(RefactorRecord.get(*fallbackKeys, where = Equals(RefactorRecord.title.ref() with "record")))
                    }
                    assertEquals(fallbackKeys.size, filtered.values.size)
                    assertEquals(fallbackKeys.size, provider.decryptions.value, "Filtered requests retain the default graph bound")
                    provider.decryptions.value = 0
                    val historical = phase("historical $size entries") {
                        store.unpooled(RefactorRecord.get(*fallbackKeys, toVersion = status.version))
                    }
                    assertEquals(fallbackKeys.size, historical.values.size)
                    assertEquals(fallbackKeys.size, provider.decryptions.value, "Historical requests retain the default graph bound")
                }
            }
        } finally { store.close() }
    }

    private suspend fun <T> phase(name: String, block: suspend () -> T): T = try {
        block()
    } catch (error: FDBException) {
        throw AssertionError("FoundationDB large-graph phase failed: $name", error)
    }

    private suspend fun openStore(provider: CountingRefactorProvider) = FoundationDBDataStore.open(
        directoryPath = listOf("maryk", "get-refactor-integration", Uuid.random().toString()),
        dataModelsById = mapOf(1u to RefactorRecord), keepAllVersions = true, fieldEncryptionProvider = provider,
    )

    private suspend fun FoundationDBDataStore.unpooled(request: GetRequest<RefactorRecord>): ValuesResponse<RefactorRecord> {
        // Isolate record and metric reuse from the independent scalar value pool.
        val response = CompletableDeferred<ValuesResponse<RefactorRecord>>()
        processGetRequest(StoreAction(request, response), Cache.forRequest(0), createReadContext())
        return response.await()
    }
}
