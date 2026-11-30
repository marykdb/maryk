package maryk.datastore.test

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Exists
import maryk.core.query.filters.Matches
import maryk.core.query.filters.Not
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.test.models.CaseInsensitivePerson
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val firstName = CaseInsensitivePerson.firstName.ref()
private val surname = CaseInsensitivePerson.surname.ref()
private val normalizedSurname = Equals(surname with "garcia lopez")
private val queryFilter = And(
    normalizedSurname, Matches("name" with "garcia"), Exists(firstName), Not(Equals(firstName with "Jose")),
)
private val queryOrder = Orders(surname.ascending(), firstName.ascending())

private suspend fun IsDataStore.addPerson(first: String, last: String) = assertIs<AddSuccess<CaseInsensitivePerson>>(
    execute(CaseInsensitivePerson.add(CaseInsensitivePerson.create {
        firstName with first
        surname with last
    })).statuses.single(),
)

private suspend fun IsDataStore.changeFirstName(key: Key<CaseInsensitivePerson>, first: String) =
    assertIs<ChangeSuccess<CaseInsensitivePerson>>(
        execute(CaseInsensitivePerson.change(key.change(Change(firstName with first)))).statuses.single(),
    )

private fun assertNormalizedIndex(fetch: FetchByIndexScan) {
    assertContentEquals(CaseInsensitivePerson.Meta.indexes!!.first().referenceStorageByteArray.bytes, fetch.index)
}

/** Live membership and order use the normalization of the same index as a finite scan. */
suspend fun assertNormalizedLiveScan(store: IsDataStore, useUpdates: Boolean) = coroutineScope {
    val existing = store.addPerson("Ana", "García López")
    val mismatch = store.addPerson("Aaron", "Ríos")
    assertEquals(emptyList(), store.execute(CaseInsensitivePerson.get(existing.key, where = normalizedSurname)).values)
    val flow = if (useUpdates) store.executeFlow(CaseInsensitivePerson.scanUpdates(
        where = queryFilter, order = queryOrder, orderedKeys = emptyList(), limit = 3u,
    )) else store.executeFlow(CaseInsensitivePerson.scan(where = queryFilter, order = queryOrder, limit = 3u))

    val events = Channel<IsUpdateResponse<CaseInsensitivePerson>>(16)
    val listener = launch { flow.collect { events.send(it) } }
    try {
        var cached = emptyList<ValuesWithMetaData<CaseInsensitivePerson>>()
        suspend fun assertView(vararg orderedKeys: Key<CaseInsensitivePerson>) {
            val scanned = store.execute(CaseInsensitivePerson.scan(where = queryFilter, order = queryOrder, limit = 3u))
            assertNormalizedIndex(assertIs<FetchByIndexScan>(scanned.dataFetchType))
            assertEquals(orderedKeys.toList(), scanned.values.map { it.key })
            withTimeout(5.seconds) {
                while (cached != scanned.values) {
                    cached = processUpdateResponse(events.receive(), cached)
                }
            }
        }

        assertView(existing.key)
        val edited = store.changeFirstName(existing.key, "Alicia")
        val edit = withTimeout(5.seconds) { assertIs<ChangeUpdate<CaseInsensitivePerson>>(events.receive()) }
        assertEquals(edited.version, edit.version)
        cached = processUpdateResponse(edit, cached)
        assertView(existing.key)
        val added = store.addPerson("Berta", "García-López")
        assertView(existing.key, added.key)
        store.changeFirstName(existing.key, "José")
        assertView(added.key, existing.key)
        store.changeFirstName(added.key, "Jose")
        assertView(existing.key)
        store.changeFirstName(mismatch.key, "Celia")
        store.addPerson("Jose", "García López")
        store.changeFirstName(existing.key, "Julia")
        assertView(existing.key)
        assertNull(withTimeoutOrNull(100.milliseconds) { events.receive() })
        assertIs<ChangeSuccess<CaseInsensitivePerson>>(store.execute(CaseInsensitivePerson.change(
            mismatch.key.change(Change(surname with "García López")),
        )).statuses.single())
        assertView(mismatch.key, existing.key)
    } finally {
        listener.cancelAndJoin()
        events.cancel()
    }
}

object NormalizedChangesPerson : RootDataModel<NormalizedChangesPerson>(
    indexes = { listOf(Normalize(NormalizedChangesPerson.surname.ref())) },
) {
    val surname by string(1u, final = true)
    val firstName by string(2u, final = true)
    val note by string(3u, required = false)
    val labels by list(4u, final = true, valueDefinition = StringDefinition(final = true))
}

val normalizedLiveScanModels = mapOf(1u to CaseInsensitivePerson, 2u to NormalizedChangesPerson)

suspend fun assertNormalizedLiveScanChanges(store: IsDataStore): Unit = coroutineScope {
    val model = NormalizedChangesPerson
    val surname = model.surname.ref()
    suspend fun add(first: String, last: String, withLabel: Boolean = true) = assertIs<AddSuccess<NormalizedChangesPerson>>(
        store.execute(model.add(model.create {
            this.firstName with first
            this.surname with last
            labels with if (withLabel) listOf("first", "second") else emptyList()
        })).statuses.single(),
    )
    val existing = add("Ana", "García López")
    add("Unlabeled", "García López", withLabel = false)
    val label = model.ref { labels.any() }
    val request = model.scanChanges(
        where = And(Equals(surname with "garcia lopez"), Exists(label)),
        order = surname.ascending(),
    )
    val scanned = store.execute(request)
    assertContentEquals(
        model.Meta.indexes!!.single().referenceStorageByteArray.bytes,
        assertIs<FetchByIndexScan>(scanned.dataFetchType).index,
    )
    val flow = store.executeFlow(request)
    val events = Channel<IsUpdateResponse<NormalizedChangesPerson>>(8)
    val listener = launch { flow.collect { events.send(it) } }
    try {
        withTimeout(5.seconds) {
            val initial = assertIs<InitialChangesUpdate<NormalizedChangesPerson>>(events.receive())
            assertEquals(listOf(existing.key), initial.changes.map { it.key })
            val changed = assertIs<ChangeSuccess<NormalizedChangesPerson>>(
                store.execute(model.change(existing.key.change(Change(model.note.ref() with "edited")))).statuses.single(),
            )
            val former = assertIs<ChangeUpdate<NormalizedChangesPerson>>(events.receive())
            assertEquals(existing.key, former.key)
            assertEquals(changed.version, former.version)
            val added = add("Berta", "García-López")
            val addition = assertIs<AdditionUpdate<NormalizedChangesPerson>>(events.receive())
            assertEquals(added.key, addition.key)
            assertEquals(added.version, addition.version)
        }
    } finally {
        listener.cancelAndJoin()
        events.cancel()
    }
}
