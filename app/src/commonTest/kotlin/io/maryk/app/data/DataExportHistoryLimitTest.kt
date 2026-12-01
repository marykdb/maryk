package io.maryk.app.data

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetChangesRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.assertStatusIs
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DataExportHistoryLimitTest {
    @Test
    fun historySourceWithOneVersionPerRequestKeepsIntermediateEdits() = runTest {
        val model = SimpleMarykModel
        val delegate = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val store = object : IsDataStore by delegate {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    require(request !is GetChangesRequest<*> || request.maxVersions == 1u)
                    return delegate.execute(request)
                }
            }
            val added = delegate.execute(model.add(model.create { value with "ha initial" })).statuses.single() as AddSuccess
            val versions = mutableListOf(added.version)
            repeat(5) { i ->
                val response = delegate.execute(model.change(added.key.change(Change(model.value.ref() with "ha edit $i"))))
                versions += (response.statuses.single() as ChangeSuccess).version
            }
            val history = loadCompleteChangesForKey(store, model, added.key, versions[4])!!
            assertEquals(versions.take(5), history.changes.map { it.version })
        } finally {
            delegate.close()
        }
    }

    @Test
    fun versionedExportRejectsRecordHistoryBeyondConfiguredLimit() = runTest {
        val store = InMemoryDataStore.open(
            keepAllVersions = true,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            val add = store.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha initial" }))
            val key = assertStatusIs<AddSuccess<SimpleMarykModel>>(add.statuses.single()).key
            repeat(2) { index ->
                store.execute(
                    SimpleMarykModel.change(
                        key.change(Change(SimpleMarykModel.ref { value } with "ha change $index"))
                    )
                )
            }

            assertFailsWith<RequestException> {
                loadCompleteChangesForKey(store, SimpleMarykModel, key, maxHistoryVersions = 2u)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun historyLoadingRejectsWideRevisionsWithinTheVersionLimit() = runTest {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to model))
        try {
            val added = assertStatusIs<AddSuccess<SimpleMarykModel>>(
                store.execute(model.add(model.create { value with "ha initial" })).statuses.single(),
            )
            repeat(3) { index ->
                val response = store.execute(model.change(added.key.change(Change(model.value.ref() with "ha edited $index"))))
                assertStatusIs<ChangeSuccess<SimpleMarykModel>>(response.statuses.single())
            }
            val failure = assertFailsWith<RequestException> {
                loadCompleteChangesForKey(store, model, added.key, maxHistoryVersions = 10u, maxHistoryBytes = 64)
            }
            assertTrue(failure.message.orEmpty().contains("byte limit"))
            assertEquals(4, loadCompleteChangesForKey(store, model, added.key, maxHistoryBytes = 1024)?.changes?.size)
        } finally {
            store.close()
        }
    }
}
