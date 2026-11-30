package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.query.filters.Equals
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.memory.InMemoryDataStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private object FilterOperandRecord : RootDataModel<FilterOperandRecord>() {
    val labels by list(1u, valueDefinition = StringDefinition())
}

class RemoteFilterOperandTest {
    @Test
    fun listWildcardEqualsMatchesAScalarMemberOverHttp() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to FilterOperandRecord))
        try {
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                remoteStoreModule(store)
            }.start(wait = false)
            try {
                val port = server.engine.resolvedConnectors().single().port
                val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
                try {
                    val record = FilterOperandRecord.create { labels with listOf("first", "second") }
                    val added = assertIs<AddSuccess<FilterOperandRecord>>(
                        store.execute(FilterOperandRecord.add(record)).statuses.single()
                    )
                    val labels = FilterOperandRecord.ref { labels.any() }
                    val match = remote.execute(FilterOperandRecord.get(added.key, where = Equals(labels with "second")))
                    assertEquals(added.key, match.values.single().key)
                    val miss = remote.execute(FilterOperandRecord.get(added.key, where = Equals(labels with "absent")))
                    assertTrue(miss.values.isEmpty())
                } finally {
                    remote.close()
                }
            } finally {
                server.stop(500, 500)
            }
        } finally {
            store.close()
        }
    }
}
