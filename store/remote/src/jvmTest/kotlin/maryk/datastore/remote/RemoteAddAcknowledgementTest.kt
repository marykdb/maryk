package maryk.datastore.remote

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.types.invoke
import maryk.core.query.createRequestContext
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.RequestType
import maryk.core.query.requests.Requests
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.IsResponse
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RemoteAddAcknowledgementTest {
    @Test
    fun addsRejectIncompleteAndMisboundRepliesAfterDispatch() = runBoundedIntegrationTest {
        val model = SimpleMarykModel
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            var truncate = false
            val wrongReply = object : IsDataStore by store {
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val response = store.execute(request)
                    if (response !is AddResponse<*>) return response
                    @Suppress("UNCHECKED_CAST")
                    val typed = response as AddResponse<DM>
                    val statuses = if (truncate) typed.statuses.dropLast(1) else typed.statuses.reversed()
                    @Suppress("UNCHECKED_CAST")
                    return typed.copy(statuses = statuses) as RP
                }
            }
            withRemoteStateStore(wrongReply) { remote, _, _ ->
                for (attempt in 0..3) {
                    truncate = attempt % 2 == 1
                    val keys = List(2) { row -> model.key(ByteArray(model.Meta.keyByteSize) { (attempt * 2 + row).toByte() }) }
                    val values = keys.mapIndexed { row, key -> key to model.create { value with "ha-row-$row" } }
                    assertFailsWith<RequestException> {
                        if (attempt < 2) remote.execute(model.add(*values.toTypedArray()))
                        else {
                            val context = model.createRequestContext()
                            val add = AddRequest.create(context = context) {
                                to with model
                                objects with values.map { it.second }
                                keysForObjects with keys
                            }
                            remote.execute(Requests.create(context = context) {
                                requests -= listOf(RequestType.Add(add))
                            })
                        }
                    }
                    assertEquals(keys, store.execute(model.get(*keys.toTypedArray())).values.map { it.key })
                }
            }
        } finally {
            store.close()
        }
    }
}
