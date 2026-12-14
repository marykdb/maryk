package maryk.datastore.memory

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.requireSingleSuccess
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.historyStates
import maryk.test.models.SimpleMarykModel

class HistoryStateRevisionTest {
    @Test
    fun rejectsAChangeWhoseHistoricalRowHasAnOlderRevision() = runTest {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(
            dataModelsById = mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true,
        )
        try {
            val added = store.execute(model.add(model.create { value with "haha-before" })).requireSingleSuccess()
            val changed = store.execute(model.change(
                added.key.change(Change(model.ref { value } with "haha-after")),
            )).requireSingleSuccess()
            val stale = object : IsDataStore by store {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = store.execute(request)
                    if (request !is GetRequest<*> || request.toVersion != changed.version) return response
                    val values = response as ValuesResponse<DM>
                    return values.copy(values = values.values.map { it.copy(lastVersion = added.version) }) as RP
                }
            }
            assertFailsWith<RequestException> {
                stale.historyStates(model.getUpdateHistory(added.key)).toList()
            }
        } finally {
            store.close()
        }
    }
}
