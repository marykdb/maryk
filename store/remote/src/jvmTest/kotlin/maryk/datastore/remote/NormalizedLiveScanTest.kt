package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.assertNormalizedLiveScan
import maryk.datastore.test.assertNormalizedLiveScanChanges
import maryk.datastore.test.normalizedLiveScanModels
import kotlin.test.Test

class NormalizedLiveScanTest {
    @Test
    fun scanMaintainsNormalizedMembershipOverHttp() = runBoundedIntegrationTest {
        withStore { assertNormalizedLiveScan(it, useUpdates = false) }
    }

    @Test
    fun scanUpdatesMaintainsNormalizedMembershipOverHttp() = runBoundedIntegrationTest {
        withStore { assertNormalizedLiveScan(it, useUpdates = true) }
    }

    @Test
    fun scanChangesDeliversRowsMatchingItsNormalizedIndexOverHttp() = runBoundedIntegrationTest {
        withStore { assertNormalizedLiveScanChanges(it) }
    }

    private suspend fun withStore(block: suspend (IsDataStore) -> Unit) {
        val store = InMemoryDataStore.open(dataModelsById = normalizedLiveScanModels, keepAllVersions = true)
        try {
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                remoteStoreModule(store)
            }.start(wait = false)
            try {
                val port = server.engine.resolvedConnectors().single().port
                val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
                try {
                    block(remote)
                } finally {
                    remote.close()
                }
            } finally {
                server.stop(0, 1_000)
            }
        } finally {
            store.close()
        }
    }
}
