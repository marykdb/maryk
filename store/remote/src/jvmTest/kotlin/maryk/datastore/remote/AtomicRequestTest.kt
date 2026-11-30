package maryk.datastore.remote

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.ServerSocket
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.change
import maryk.core.query.requests.change
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.test.InterruptedAtomicRecord
import maryk.datastore.test.interruptedAtomicKey
import maryk.datastore.test.interruptedAtomicModels
import maryk.datastore.test.seedInterruptedAtomicRecords
import kotlin.test.assertIs
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.Requests
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.get
import maryk.core.models.key
import maryk.datastore.shared.transaction
import kotlin.test.assertFailsWith
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertNull
import maryk.datastore.shared.supportsAtomicRequests
import maryk.datastore.test.dataModelsForTests
import maryk.datastore.test.runTransactionDataStoreTests
import maryk.datastore.test.runAtomicDataStoreTests
import maryk.test.models.SimpleMarykModel
import maryk.test.models.Person
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AtomicRequestTest {
    @Test
    fun ordinaryCommitNeedsEverySubmittedRecordAcknowledged() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests, keepAllVersions = true)
        val backend = object : IsDataStore by store, AtomicDataStore by store, TransactionalDataStore by store {
            var omitAddResult = true
            var omitDeleteResult = true

            override suspend fun executeAtomic(request: AtomicRequest): AtomicResponse {
                val response = store.executeAtomic(request)
                if (!omitAddResult) return response
                omitAddResult = false
                return response.copy(responses = response.responses.take(1))
            }

            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                val response = store.executeTransaction(request)
                if (!request.commit || !omitDeleteResult) return response
                omitDeleteResult = false
                val deletion = assertIs<DeleteResponse<*>>(response.responses.single())
                return response.copy(responses = listOf(deletion.copy(statuses = emptyList())))
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(backend) }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try {
                val records = listOf("haha-first", "haha-second").map { text -> SimpleMarykModel.create { value with text } }
                val keys = records.map { SimpleMarykModel.key(it) }
                val adds = AtomicRequest("add-two-records", keys.zip(records).map { SimpleMarykModel.add(it) })
                assertEquals(AtomicStatus.OutcomeUnknown, remote.executeAtomic(adds).status)
                val confirmed = remote.executeAtomic(adds)
                assertEquals(AtomicStatus.Committed, confirmed.status)
                val added = confirmed.responses.map { assertIs<AddSuccess<*>>(assertIs<AddResponse<*>>(it).statuses.single()) }
                assertEquals(keys, added.map { it.key })
                assertEquals(added.map { it.version }, store.execute(SimpleMarykModel.get(*keys.toTypedArray())).values.map { it.lastVersion })

                val deletion = SimpleMarykModel.delete(*keys.toTypedArray())
                val transaction = TransactionRequest("delete-two-records", listOf(SimpleMarykModel.get(keys.first()), deletion), commit = true)
                assertEquals(TransactionStatus.OutcomeUnknown, remote.executeTransaction(transaction).status)
                val resolved = remote.executeTransaction(transaction)
                assertEquals(TransactionStatus.Committed, resolved.status)
                val deleted = assertIs<DeleteResponse<*>>(resolved.responses.single()).statuses.map { assertIs<DeleteSuccess<*>>(it) }
                val stored = store.execute(SimpleMarykModel.get(*keys.toTypedArray(), filterSoftDeleted = false)).values
                assertEquals(keys, stored.map { it.key })
                assertTrue(stored.all { it.isDeleted })
                assertEquals(stored.map { it.lastVersion }, deleted.map { it.version })
            } finally {
                remote.close()
            }
        } finally {
            server.stop(0, 1000)
            store.close()
        }
    }

    @Test
    fun incompleteCommitAcknowledgementCanBeResolvedWithoutReapplyingWrites() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = interruptedAtomicModels)
        val key = interruptedAtomicKey(1)
        fun withoutAllocation(responses: List<*>): ChangeResponse<*> {
            val status = assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(responses.single()).statuses.single())
            return ChangeResponse(InterruptedAtomicRecord, listOf(ChangeSuccess(status.version, null)))
        }
        val backend = object : IsDataStore by store, AtomicDataStore by store, TransactionalDataStore by store {
            private var omitAtomicAllocation = true
            private var omitTransactionAllocation = true

            override suspend fun executeAtomic(request: AtomicRequest): AtomicResponse {
                val response = store.executeAtomic(request)
                if (!omitAtomicAllocation) return response
                omitAtomicAllocation = false
                assertEquals(AtomicStatus.Committed, response.status)
                return response.copy(responses = listOf(withoutAllocation(response.responses)))
            }

            override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                val response = store.executeTransaction(request)
                if (!request.commit || !omitTransactionAllocation) return response
                omitTransactionAllocation = false
                assertEquals(TransactionStatus.Committed, response.status)
                return response.copy(responses = listOf(withoutAllocation(response.responses)))
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(backend) }.start(wait = false)
        try {
            seedInterruptedAtomicRecords(store)
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try {
                val reference = InterruptedAtomicRecord.ref { allocated }
                val atomicChange = InterruptedAtomicRecord.change(key.change(IncMapChange(reference.change(addValues = listOf("atomic")))))
                val atomic = AtomicRequest("incomplete-atomic-ack", atomicChange)
                assertEquals(AtomicStatus.OutcomeUnknown, remote.executeAtomic(atomic).status)
                val resolvedAtomic = remote.executeAtomic(atomic)
                assertEquals(AtomicStatus.Committed, resolvedAtomic.status)
                val atomicStatus = assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(resolvedAtomic.responses.single()).statuses.single())
                assertEquals(2u, assertIs<UInt>(assertIs<IncMapAddition>(atomicStatus.changes?.single()).additions.single().addedKeys?.single()))

                val transactionChange = InterruptedAtomicRecord.change(key.change(IncMapChange(reference.change(addValues = listOf("transaction")))))
                val transaction = TransactionRequest("incomplete-transaction-ack", listOf(InterruptedAtomicRecord.get(key), transactionChange), commit = true)
                assertEquals(TransactionStatus.OutcomeUnknown, remote.executeTransaction(transaction).status)
                val resolvedTransaction = remote.executeTransaction(transaction)
                assertEquals(TransactionStatus.Committed, resolvedTransaction.status)
                val transactionStatus = assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(resolvedTransaction.responses.single()).statuses.single())
                assertEquals(3u, assertIs<UInt>(assertIs<IncMapAddition>(transactionStatus.changes?.single()).additions.single().addedKeys?.single()))
                assertEquals(mapOf(2u to "atomic", 3u to "transaction"),
                    store.execute(InterruptedAtomicRecord.get(key)).values.single().values { allocated }?.filterKeys { it >= 2u })
            } finally {
                remote.close()
            }
        } finally {
            server.stop(0, 1000)
            store.close()
        }
    }

    @Test
    fun generatedValuesMatchTheCommittedRemoteRequest() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = interruptedAtomicModels)
        val inputs = mutableListOf("submitted")
        val port = ServerSocket(0).use { it.localPort }
        val server = RemoteStoreServer(store).start("127.0.0.1", port, wait = false,
            config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer {
                if (it.modelName == InterruptedAtomicRecord.Meta.name) inputs[0] = "changed after transmission"
                true
            }))
        try {
            seedInterruptedAtomicRecords(store)
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try {
                inputs[0] = "submitted"
                val key = interruptedAtomicKey(1)
                val change = IncMapChange(InterruptedAtomicRecord.ref { allocated }.change(addValues = inputs))
                val response = remote.executeAtomic(AtomicRequest("owned-response", InterruptedAtomicRecord.change(key.change(change))))
                assertEquals(AtomicStatus.Committed, response.status)
                assertEquals("changed after transmission", inputs.single())
                val status = assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(response.responses.single()).statuses.single())
                val added = status.changes.orEmpty().filterIsInstance<IncMapAddition>().single().additions.single()
                assertEquals("submitted", added.addedValues?.single())
                assertEquals("submitted", store.execute(InterruptedAtomicRecord.get(key)).values.single().values { allocated }?.get(2u))
            } finally { remote.close() }
        } finally { server.stop(0, 1000); store.close() }
    }

    @Test
    fun sharedAtomicContractThroughRemote() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests, keepAllVersions = true, keepUpdateHistoryIndex = true)
        val port = ServerSocket(0).use { it.localPort }
        val server = RemoteStoreServer(store).start("127.0.0.1", port, wait = false)
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try {
                assertTrue(remote.supportsAtomicRequests)
                runAtomicDataStoreTests(remote); runTransactionDataStoreTests(remote)
            } finally { remote.close() }
        } finally { server.stop(0, 1000); store.close() }
    }

    @Test
    fun unsupportedBackendHasNoAtomicLimitReport() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        val legacy = object : IsDataStore by store { }
        val port = ServerSocket(0).use { it.localPort }
        val server = RemoteStoreServer(legacy).start("127.0.0.1", port, wait = false)
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try {
                assertEquals(false, remote.supportsAtomicRequests)
                assertNull(remote.atomicCapabilities)
            } finally { remote.close() }
        } finally { server.stop(0, 1000); store.close() }
    }

    @Test
    fun authorizesEveryModelBeforeWriting() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        val port = ServerSocket(0).use { it.localPort }
        val server = RemoteStoreServer(store).start("127.0.0.1", port, wait = false,
            config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer { it.modelName != Person.Meta.name }))
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try {
                val request = AtomicRequest("authorization", SimpleMarykModel.add(SimpleMarykModel.create { value with "haha-allowed" }),
                    Person.add(Person.create { firstName with "Denied"; surname with "Person" }))
                assertEquals(AtomicStatus.Rejected, remote.executeAtomic(request).status)
                assertTrue(store.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
                assertTrue(store.execute(Person.scan(allowTableScan = true)).values.isEmpty())
            } finally { remote.close() }
        } finally { server.stop(0, 1000); store.close() }
    }
    @Test
    fun remoteBatchJoinsTheAmbientTransaction() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        val port = ServerSocket(0).use { it.localPort }
        val server = RemoteStoreServer(store).start("127.0.0.1", port, wait = false)
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try {
                val values = SimpleMarykModel.create { value with "haha-batch-private" }
                val key = SimpleMarykModel.key(values)
                assertFailsWith<IllegalStateException> {
                    remote.transaction {
                        val responses = remote.execute(Requests(SimpleMarykModel.add(key to values), SimpleMarykModel.get(key)))
                        assertEquals(2, responses.size)
                        assertTrue(store.execute(SimpleMarykModel.get(key)).values.isEmpty())
                        error("Discard the entire batch")
                    }
                }
                assertTrue(store.execute(SimpleMarykModel.get(key)).values.isEmpty())
            } finally { remote.close() }
        } finally { server.stop(0, 1000); store.close() }
    }

    @Test
    fun transactionContractWithoutHistoryThroughRemote() = runBoundedIntegrationTest {
        val store = InMemoryDataStore.open(dataModelsById = dataModelsForTests)
        val port = ServerSocket(0).use { it.localPort }
        val server = RemoteStoreServer(store).start("127.0.0.1", port, wait = false)
        try {
            val remote = RemoteDataStore.connect(RemoteStoreConfig(baseUrl = "http://127.0.0.1:$port"))
            try { runTransactionDataStoreTests(remote) } finally { remote.close() }
        } finally { server.stop(0, 1000); store.close() }
    }

}
