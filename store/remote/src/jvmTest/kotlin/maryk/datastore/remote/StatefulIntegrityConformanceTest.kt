package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.test.StatefulIntegrityRecord
import maryk.datastore.test.assertStatefulIntegrity
import kotlin.test.Test

class StatefulIntegrityConformanceTest {
    @Test
    fun generatedSequencesRetainTheirIndependentStateAndHistoryOverHttp() = runBoundedIntegrationTest {
        val cleanup = mutableListOf<suspend () -> Unit>()
        try {
            assertStatefulIntegrity(
                open = {
                    val store = InMemoryDataStore.open(
                        dataModelsById = mapOf(1u to StatefulIntegrityRecord),
                        keepAllVersions = true,
                        keepUpdateHistoryIndex = true,
                    )
                    cleanup += { store.close() }
                    val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(store) }
                    cleanup += { server.stop(500, 500) }
                    server.start(wait = false)
                    val port = server.engine.resolvedConnectors().single().port
                    RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port")).also { remote ->
                        cleanup += { remote.close() }
                    }
                },
                supportsReopen = false,
            )
        } finally {
            withContext(NonCancellable) {
                cleanup.asReversed().forEach { it() }
            }
        }
    }
}
