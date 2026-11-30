package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.index.AnyOf
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

object ReversedSearchDocument : RootDataModel<ReversedSearchDocument>(indexes = {
    val source = ReversedSearchDocument.title.ref()
    listOf(AnyOf("reversed", Reversed(source)), AnyOf("mixed", Reversed(source), Normalize(source)))
}) {
    val title by string(1u)
    val label by string(2u)
}

suspend fun assertReversedNamedSearch(store: IsDataStore) {
    val model = ReversedSearchDocument
    val term = "Émilie😀"
    val added = store.execute(model.add(*listOf(term, "$term-Claire", "Émilio").mapIndexed { index, text ->
        model.create {
            title with text
            label with "row-$index"
        }
    }.toTypedArray())).statuses.map { assertIs<AddSuccess<ReversedSearchDocument>>(it) }
    val keys = added.map { it.key }
    val labels = keys.withIndex().associate { (index, key) -> key to "row-$index" }
    val select = model.graph { listOf(label) }

    suspend fun checkSearch(filter: IsFilter, expected: Set<Key<ReversedSearchDocument>>, version: ULong?) {
        val direct = store.execute(model.get(*keys.toTypedArray(), select = select, where = filter, toVersion = version))
        assertEquals(expected, direct.values.map { it.key }.toSet())
        val indexed = store.execute(model.scan(select = select, where = filter, toVersion = version))
        assertIs<FetchByIndexScan>(indexed.dataFetchType)
        val ordered = indexed.values.map { it.key }
        assertEquals(expected, ordered.toSet())
        assertEquals(expected.size, ordered.size)
        for (record in direct.values + indexed.values) {
            assertEquals(model.create { label with labels.getValue(record.key) }, record.values)
        }
        if (ordered.size > 1) {
            val first = store.execute(model.scan(select = select, where = filter, toVersion = version, limit = 1u))
            val next = store.execute(model.scan(select = select, where = filter, toVersion = version, limit = 1u,
                cursor = assertNotNull(first.nextCursor)))
            assertEquals(ordered, (first.values + next.values).map { it.key })
        }
    }

    suspend fun verify(version: ULong?, edited: Boolean) {
        val exact = if (edited) emptySet() else setOf(keys[0])
        val prefix = if (edited) setOf(keys[1]) else setOf(keys[0], keys[1])
        for (index in listOf("reversed", "mixed")) {
            checkSearch(Matches(index with term), exact, version)
            checkSearch(MatchesPrefix(index with term), prefix, version)
            checkSearch(MatchesRegEx(index with Regex("$term.*")), prefix, version)
        }
    }

    verify(null, edited = false)
    assertIs<ChangeSuccess<ReversedSearchDocument>>(store.execute(
        model.change(keys[0].change(Change(model.title.ref() with "different"))),
    ).statuses.single())
    verify(null, edited = true)
    if (store.keepAllVersions) verify(added.maxOf { it.version }, edited = false)
}
