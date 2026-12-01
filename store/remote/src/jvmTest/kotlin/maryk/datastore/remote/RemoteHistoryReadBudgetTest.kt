package maryk.datastore.remote

import java.util.concurrent.CopyOnWriteArrayList
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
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
import maryk.datastore.shared.DataStoreReadBudgetExceeded
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.readCompleteRecordHistory
import maryk.datastore.shared.readCompleteRecordHistoryWithinByteLimit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private object BudgetRecord : RootDataModel<BudgetRecord>() {
    val value by string(1u)
}

private class MaterializationLimit : RequestException("Materialization budget exceeded"), DataStoreReadBudgetExceeded

class RemoteHistoryReadBudgetTest {
    @Test
    fun backendReadBudgetRetriesAtTheSameCutoffOverHttp() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to BudgetRecord), keepAllVersions = true)
        try {
            val key = seed(store, 7, 16)
            val expected = requireNotNull(store.readCompleteRecordHistory(BudgetRecord, key))
            val cutoff = expected.changes.last().version
            val requestedPages = CopyOnWriteArrayList<Pair<ULong?, UInt>>()
            val constrainedStore = object : IsDataStore by store {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    if (request is GetChangesRequest<*>) {
                        requestedPages += request.toVersion to request.maxVersions
                        if (request.maxVersions > 2u) throw MaterializationLimit()
                    }
                    return store.execute(request)
                }
            }
            withRemoteStateStore(constrainedStore) { remote, _, _ ->
                assertEquals(expected, remote.readCompleteRecordHistory(BudgetRecord, key, toVersion = cutoff))
            }
            assertTrue(requestedPages.first().second > 2u)
            assertTrue(requestedPages.any { it.second == 2u })
            assertEquals(requestedPages.first().first, requestedPages.first { it.second == 2u }.first)
        } finally {
            store.close()
        }
    }

    @Test
    fun historyLargerThanOneWireFrameReadsEveryRevision() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to BudgetRecord), keepAllVersions = true)
        try {
            val key = seed(store, 23, 800_000)
            val expected = store.readCompleteRecordHistory(BudgetRecord, key)
            assertEquals(24, expected?.changes?.size)
            withRemoteStateStore(store) { remote, _, _ ->
                assertEquals(expected, remote.readCompleteRecordHistory(BudgetRecord, key))
                assertEquals(expected, remote.readCompleteRecordHistoryWithinByteLimit(BudgetRecord, key, 32 * 1024 * 1024))
            }
        } finally {
            store.close()
        }
    }

    private suspend fun seed(store: InMemoryDataStore, changes: Int, payloadSize: Int) =
        assertIs<AddSuccess<BudgetRecord>>(store.execute(BudgetRecord.add(
            BudgetRecord.create { value with "first" },
        )).statuses.single()).key.also { key ->
            repeat(changes) { index ->
                val value = ('a' + index).toString().repeat(payloadSize)
                assertIs<ChangeSuccess<BudgetRecord>>(store.execute(
                    BudgetRecord.change(key.change(Change(BudgetRecord.value.ref() with value))),
                ).statuses.single())
            }
        }
}
