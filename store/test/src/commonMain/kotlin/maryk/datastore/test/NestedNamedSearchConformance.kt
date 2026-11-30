package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.SInt32
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SecondaryIndexMaintenance

private val innerMap = MapDefinition(keyDefinition = StringDefinition(), valueDefinition = StringDefinition())

object NestedSearchDocument : RootDataModel<NestedSearchDocument>(indexes = {
    val model = NestedSearchDocument
    val selectedGroup = model.ref { groups at "selected" }
    listOf(AnyOf("members", innerMap.anyKeyRef(selectedGroup)))
}) {
    val id by number(1u, SInt32, final = true)
    val groups by map(2u, keyDefinition = StringDefinition(), valueDefinition = innerMap)
}

suspend fun assertNestedNamedSearch(store: IsDataStore): Unit = withContext(Dispatchers.Default) {
    val model = NestedSearchDocument
    val records = listOf(
        model.create { id with 1; groups with mapOf("selected" to mapOf("match" to "first")) },
        model.create { id with 2; groups with mapOf("selected" to mapOf("matching" to "second", "matz" to "another")) },
        model.create { id with 3; groups with mapOf("unselected" to mapOf("match" to "wrong group")) },
    )
    val added = store.execute(model.add(*records.toTypedArray())).statuses
        .map { assertIs<AddSuccess<NestedSearchDocument>>(it) }
    val keys = added.map { it.key }
    val cutoff = added.maxOf { it.version }
    val filter = MatchesPrefix("members" with "mat")
    val selection = model.graph { listOf(id) }
    val fullRequest = model.scan(where = filter, select = selection)

    suspend fun assertFirstWindow(at: ULong?) {
        val all = store.execute(model.scan(where = filter, select = selection, toVersion = at))
        val first = store.execute(model.scan(where = filter, select = selection, toVersion = at, limit = 1u))
        val second = store.execute(model.scan(where = filter, select = selection, toVersion = at, limit = 1u,
            cursor = assertNotNull(first.nextCursor)))
        val remaining = second.nextCursor?.let { cursor ->
            store.execute(model.scan(where = filter, select = selection, toVersion = at, limit = 1u, cursor = cursor)).values
        }.orEmpty()
        val anchored = store.execute(model.scan(where = filter, select = selection, toVersion = at,
            startKey = keys[0], includeStart = false))
        val direct = store.execute(model.get(*keys.toTypedArray(), where = filter, select = selection, toVersion = at))
        assertIs<FetchByIndexScan>(all.dataFetchType)
        assertEquals(listOf(1, 2), all.values.map { it.values { id } })
        assertEquals(all.values, direct.values)
        assertEquals(all.values, first.values + second.values + remaining)
        assertEquals(all.values.drop(1), anchored.values)
    }

    assertFirstWindow(null)
    assertEquals(listOf(keys[0]), store.execute(model.scan(where = Matches("members" with "match"))).values.map { it.key })
    val events = Channel<IsUpdateResponse<NestedSearchDocument>>(8)
    val collector = launch { store.executeFlow(fullRequest).collect { events.send(it) } }
    try {
        var cache = emptyList<ValuesWithMetaData<NestedSearchDocument>>()
        suspend fun expect(vararg ids: Int) {
            val fresh = store.execute(fullRequest).values
            assertEquals(ids.toList(), fresh.map { it.values { id } })
            withTimeout(5.seconds) {
                while (cache != fresh) cache = processUpdateResponse(events.receive(), cache)
            }
        }
        expect(1, 2)
        val selectedGroup = model.ref { groups at "selected" }
        val changed = store.execute(model.change(
            keys[0].change(Change(selectedGroup with mapOf("different" to "changed"))),
        )).statuses.single()
        assertIs<ChangeSuccess<NestedSearchDocument>>(changed, changed.toString())
        expect(2)
        assertEquals(emptyList(), store.execute(model.scan(where = Matches("members" with "match"))).values)
        val addedToIndex = store.execute(model.change(
            keys[2].change(Change(model.groups.ref() with mapOf("selected" to mapOf("math" to "now selected")))),
        )).statuses.single()
        assertIs<ChangeSuccess<NestedSearchDocument>>(addedToIndex, addedToIndex.toString())
        expect(2, 3)
        if (store.keepAllVersions) assertFirstWindow(cutoff)
        assertIs<DeleteSuccess<NestedSearchDocument>>(store.execute(model.delete(keys[2])).statuses.single())
        expect(2)
        if (store.keepAllVersions) assertFirstWindow(cutoff)
        (store as? SecondaryIndexMaintenance)?.verifySecondaryIndexes(1u)?.let { check ->
            assertTrue(check.isComplete, check.toString())
        }
    } finally {
        collector.cancelAndJoin()
        events.cancel()
    }
}
