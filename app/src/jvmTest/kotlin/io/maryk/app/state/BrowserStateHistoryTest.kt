package io.maryk.app.state

import kotlinx.coroutines.runBlocking
import io.maryk.app.data.DataExportFormat
import io.maryk.app.data.dataExportFileNames
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.responses.IsResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.memory.InMemoryDataStore
import maryk.core.query.responses.statuses.AddSuccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull

class BrowserStateHistoryTest {
    @Test
    fun importPathResolvesCaseDistinctModelNamesExactly() {
        val models = listOf(ModelEntry("Person", 1u), ModelEntry("person", 2u))

        assertEquals(1u, resolveModelIdFromImportPath("Person.data.json", models))
        assertEquals(2u, resolveModelIdFromImportPath("person.data.json", models))
        val exportedNames = dataExportFileNames(models.map { it.name }, DataExportFormat.JSON)
        assertEquals(1u, resolveModelIdFromImportPath(exportedNames.getValue("Person"), models))
        assertEquals(2u, resolveModelIdFromImportPath(exportedNames.getValue("person"), models))
        assertNull(resolveModelIdFromImportPath("PERSON.data.json", models))
    }

    @Test
    fun loadAllChangesIncludesHistoryOlderThanMaxVersionsWindow() = runBlocking {
        val store = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to HistoryModel),
        )
        try {
            val add = store.execute(
                HistoryModel.add(
                    HistoryModel.create {
                        id with 8u
                        number with 2_000u
                    }
                )
            )
            val key = (add.statuses.single() as AddSuccess<HistoryModel>).key
            repeat(1_001) { index ->
                store.execute(
                    HistoryModel.change(
                        key.change(Change(HistoryModel.ref { number } with index.toUInt()))
                    )
                )
            }

            val history = loadAllChanges(store, HistoryModel, key)
            assertEquals(1_002, history.size)
            assertEquals(
                2_000u,
                history.first().changes
                    .filterIsInstance<Change>()
                    .flatMap { it.referenceValuePairs }
                    .single { it.reference == HistoryModel.ref { number } }
                    .value,
            )
        } finally {
            store.close()
        }
    }

    @Test
    fun loadAllChangesFallsBackToSingleVersionRequest() = runBlocking {
        val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to HistoryModel))
        val singleVersionStore = object : IsDataStore by store {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ,
            ): RP {
                if (request is GetChangesRequest<*> && request.maxVersions > 1u) {
                    throw IllegalStateException("backend only accepts maxVersions=1")
                }
                return store.execute(request)
            }
        }
        try {
            val add = store.execute(HistoryModel.add(HistoryModel.create { id with 7u; number with 42u }))
            val key = (add.statuses.single() as AddSuccess<HistoryModel>).key
            for (number in 43u..45u) {
                store.execute(HistoryModel.change(key.change(Change(HistoryModel.ref { this.number } with number))))
            }

            val changes = loadAllChanges(singleVersionStore, HistoryModel, key)
            assertEquals(4, changes.size)
            assertTrue(ObjectCreate in changes.first().changes)
            assertEquals(listOf(42u, 43u, 44u, 45u), changes.map { change ->
                change.changes.filterIsInstance<Change>().flatMap { it.referenceValuePairs }
                    .single { it.reference == HistoryModel.ref { number } }.value
            })
        } finally {
            store.close()
        }
    }
}

private object HistoryModel : RootDataModel<HistoryModel>(
    keyDefinition = {
        HistoryModel.run { id.ref() }
    },
) {
    val id by number(index = 1u, type = UInt32, final = true)
    val number by number(index = 2u, type = UInt32)
}
