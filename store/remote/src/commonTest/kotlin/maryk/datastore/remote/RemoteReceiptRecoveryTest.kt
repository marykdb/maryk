package maryk.datastore.remote

import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.http.encodedPath
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import maryk.core.models.key
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.getChanges
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.beginTransaction
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

class RemoteReceiptRecoveryTest {
    @Test
    fun retainedCommitRecoversThroughThePlatformHttpClient() = runTest(timeout = 45.seconds) {
        withContext(Dispatchers.Default) {
            val model = SimpleMarykModel
            val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
            val original = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(store) }.start(wait = false)
            try {
                val port = atomic(original.engine.resolvedConnectors().single().port)
                val staleConnection = atomic(false)
                // Keep the client's logical endpoint while switching to the new listener.
                val fault = createClientPlugin("ReceiptRecoveryConnectionFault") {
                    onRequest { request, _ ->
                        if (request.url.encodedPath == RemoteStoreProtocol.executePath &&
                            staleConnection.compareAndSet(expect = true, update = false)
                        ) {
                            throw IOException("Simulated closed pooled connection")
                        }
                        request.url.port = port.value
                    }
                }
                val platform = createDefaultHttpClient()
                val http = platform.config { install(fault) }
                try {
                    val remote = RemoteDataStore.connect(
                        RemoteStoreConfig("http://127.0.0.1:${port.value}", httpClient = http)
                    )
                    try {
                        var lost: TransactionResponse? = null
                        val transport = object : IsDataStore by remote, TransactionalDataStore by remote {
                            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                                val response = remote.executeTransaction(request)
                                if (request.commit && lost == null) {
                                    assertEquals(TransactionStatus.Committed, response.status)
                                    lost = response
                                    error("Simulated lost commit confirmation")
                                }
                                return response
                            }
                        }
                        val values = model.create { value with "haha-receipt" }
                        val key = model.key(values)
                        val transaction = transport.beginTransaction()
                        transaction.execute(model.add(key to values))
                        assertEquals(TransactionStatus.OutcomeUnknown, transaction.commit().status)
                        val receipt = assertNotNull(lost)
                        original.stop(0, 1000)
                        val replacement = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                            remoteStoreModule(store)
                        }.start(wait = false)
                        try {
                            port.value = replacement.engine.resolvedConnectors().single().port
                            staleConnection.value = true
                            assertEquals(receipt, transaction.resolveCommit())
                            assertFalse(staleConnection.value)
                            assertEquals(listOf(receipt.version), store.execute(model.getChanges(key))
                                .changes.single().changes.map { it.version })
                        } finally {
                            replacement.stop(0, 1000)
                        }
                    } finally {
                        remote.close()
                    }
                } finally {
                    http.close()
                    platform.close()
                }
            } finally {
                original.stop(0, 1000)
                store.close()
            }
        }
    }
}
