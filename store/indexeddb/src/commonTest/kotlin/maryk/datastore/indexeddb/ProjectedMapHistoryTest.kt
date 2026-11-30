package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.fromChanges
import maryk.core.models.graph
import maryk.core.properties.graph.graph
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.test.models.SelectionIntegrityLeaf
import maryk.test.models.SelectionIntegrityModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProjectedMapHistoryTest {
    @Test
    fun getChangesReplaysRecreatedMapAndOmitsAnUnchangedProjection() = runTest {
        assertProjectedMapHistory(indexedHistory = false)
    }

    @Test
    fun indexedHistoryReplaysRecreatedMapAndOmitsAnUnchangedProjection() = runTest {
        assertProjectedMapHistory(indexedHistory = true)
    }

    private suspend fun assertProjectedMapHistory(indexedHistory: Boolean) {
        installIndexedDbForTests()
        val model = SelectionIntegrityModel
        val store = IndexedDbDataStore.open(
            "projected-map-history-${Random.nextInt()}", mapOf(1u to model),
            keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val leaf = SelectionIntegrityLeaf.create { first with "before" }
            val added = assertIs<AddSuccess<SelectionIntegrityModel>>(store.execute(model.add(model.create {
                records with mapOf("visible" to leaf)
                details with SelectionIntegrityLeaf.create {
                    first with "before"
                    children with mapOf("visible" to leaf)
                }
            })).statuses.single())
            val newDetails = SelectionIntegrityLeaf.create { first with "after" }
            val recreated = assertIs<ChangeSuccess<SelectionIntegrityModel>>(store.execute(model.change(added.key.change(
                Change(model.ref { records } with null, model.ref { records.at("hidden") } with leaf,
                    model.ref { details } with newDetails, model.ref { details { children.at("hidden") } } with leaf),
            ))).statuses.single())
            val hiddenOnly = assertIs<ChangeSuccess<SelectionIntegrityModel>>(store.execute(model.change(added.key.change(
                Change(model.ref { records.at("another-hidden") } with leaf),
            ))).statuses.single())
            assertTrue(hiddenOnly.version > recreated.version)

            val select = model.graph {
                listOf(records.graph("visible") { listOf(first) }, graph(details) {
                    listOf(first, children.graph("visible") { listOf(first) })
                })
            }
            val expected = model.create {
                records with emptyMap()
                details with SelectionIntegrityLeaf.create {
                    first with "after"
                    children with emptyMap()
                }
            }
            assertEquals(expected, store.execute(model.get(
                added.key, select = select, toVersion = hiddenOnly.version,
            )).values.single().values)

            val replayed = if (indexedHistory) {
                val updates = store.execute(model.scanUpdateHistory(
                    select = select, fromVersion = added.version, toVersion = hiddenOnly.version,
                )).updates.asReversed()
                assertEquals(listOf(added.version, recreated.version), updates.map { it.version })
                val creation = assertIs<AdditionUpdate<SelectionIntegrityModel>>(updates[0])
                val change = assertIs<ChangeUpdate<SelectionIntegrityModel>>(updates[1])
                creation.values.change(change.changes)
            } else {
                val changes = store.execute(model.getChanges(
                    added.key, select = select, toVersion = hiddenOnly.version, maxVersions = 100u,
                )).changes.single().changes
                assertEquals(listOf(added.version, recreated.version), changes.map { it.version })
                model.fromChanges(null, changes.flatMap { it.changes })
            }
            assertEquals(expected, replayed)
        } finally {
            store.close()
        }
    }
}
