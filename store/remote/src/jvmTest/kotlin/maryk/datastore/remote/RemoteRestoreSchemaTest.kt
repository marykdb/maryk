package maryk.datastore.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.embeddedServer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import maryk.core.query.ValuesWithMetaData
import maryk.core.values.Values
import maryk.datastore.shared.DataStoreStateBackupChunk
import maryk.core.models.DataModel
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.types.Version
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.RequestType
import maryk.core.query.requests.Requests
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.scan
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.beginTransaction
import maryk.core.models.migration.StorageFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RemoteRestoreSchemaTest {
    @Test
    fun restartRebindsReadsButKeepsTheOriginalWriteBinding() = runBoundedIntegrationTest<Unit> {
        val model = SignedHistoryRecord
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val initial = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(store) }.start(wait = false)
        val client = HttpClient(CIO) { defaultRequest { header(HttpHeaders.Connection, "close") } }
        try {
            val port = initial.engine.resolvedConnectors().single().port
            val config = RemoteStoreConfig("http://127.0.0.1:$port", httpClient = client,
                flowRetryPolicy = RemoteFlowRetryPolicy(maxReconnectAttempts = 20u))
            val remote = RemoteDataStore.connect(config)
            val reader = RemoteDataStore.connect(config)
            try {
                val values = model.create { value with -4 }
                val key = model.key(values)
                val updates = Channel<Any>(Channel.UNLIMITED)
                val collecting = launch { remote.executeFlow(model.get(key)).collect { updates.send(it) } }
                try {
                    assertTrue(assertIs<InitialValuesUpdate<SignedHistoryRecord>>(updates.receive()).values.isEmpty())
                    initial.stop(0, 1000)
                    store.execute(model.add(key to values))
                    val replacement = embeddedServer(ServerCIO, host = "127.0.0.1", port = port) {
                        remoteStoreModule(store)
                    }.start(wait = false)
                    try {
                        replacement.engine.resolvedConnectors()
                        assertEquals(-4, reader.execute(model.get(key)).values.single().values { value })
                        val resumed = assertIs<InitialValuesUpdate<SignedHistoryRecord>>(updates.receive())
                        assertEquals(-4, resumed.values.single().values { value })
                        val writeError = assertFailsWith<RemoteHttpStatusException> { reader.execute(model.add(values)) }
                        assertEquals(HttpStatusCode.Conflict, writeError.status)
                    } finally {
                        replacement.stop(0, 1000)
                    }
                } finally {
                    collecting.cancelAndJoin()
                    updates.cancel()
                }
            } finally {
                reader.close()
                remote.close()
            }
        } finally {
            client.close()
            initial.stop(0, 1000)
            store.close()
        }
    }

    @Test
    fun independentDatastoreCannotTakeOverAnExistingReaderOrSubscription() = runBoundedIntegrationTest<Unit> {
        val model = SignedHistoryRecord
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val originalValues = model.create { value with -9 }
        val key = model.key(originalValues)
        source.execute(model.add(key to originalValues))
        target.execute(model.add(key to model.create { value with -7 }))
        val original = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            remoteStoreModule(source)
        }.start(wait = false)
        val http = HttpClient(CIO) { defaultRequest { header(HttpHeaders.Connection, "close") } }
        try {
            val port = original.engine.resolvedConnectors().single().port
            val config = RemoteStoreConfig("http://127.0.0.1:$port", httpClient = http,
                flowRetryPolicy = RemoteFlowRetryPolicy(maxReconnectAttempts = 20u))
            val remote = RemoteDataStore.connect(config)
            try {
                val events = Channel<Int>(Channel.UNLIMITED)
                val flow = async {
                    runCatching {
                        remote.executeFlow(model.get(key)).take(2).collect { update ->
                            val rows = assertIs<InitialValuesUpdate<SignedHistoryRecord>>(update).values
                            events.send(rows.single().values { value }!!)
                        }
                    }.exceptionOrNull()
                }
                try {
                    assertEquals(-9, withTimeout(12_000) { events.receive() })
                    original.stop(0, 1000)
                    val replacement = embeddedServer(ServerCIO, host = "127.0.0.1", port = port) {
                        remoteStoreModule(target)
                    }.start(wait = false)
                    try {
                        replacement.engine.resolvedConnectors()
                        val subscription = withTimeout(12_000) { flow.await() }
                        val unary = runCatching { remote.execute(model.get(key)) }
                        val foreign = events.tryReceive().getOrNull()
                        val row = unary.getOrNull()?.values?.singleOrNull()?.values?.invoke { value }
                        assertTrue(subscription is RemoteHttpStatusException && unary.exceptionOrNull() is RemoteHttpStatusException,
                            "Foreign subscription row=$foreign unary row=$row")
                        assertEquals(HttpStatusCode.Conflict, assertIs<RemoteHttpStatusException>(subscription).status)
                        assertEquals(HttpStatusCode.Conflict, assertIs<RemoteHttpStatusException>(unary.exceptionOrNull()).status)
                        assertEquals(null, foreign)
                        assertTrue(events.tryReceive().isFailure)
                        val fresh = RemoteDataStore.connect(config)
                        try {
                            assertEquals(-7, fresh.execute(model.get(key)).values.single().values { value })
                        } finally {
                            fresh.close()
                        }
                    } finally {
                        replacement.stop(0, 1000)
                    }
                } finally {
                    flow.cancelAndJoin()
                    events.cancel()
                }
            } finally {
                remote.close()
            }
        } finally {
            original.stop(0, 1000)
            http.close()
            source.close()
            target.close()
        }
    }

    @Test
    fun sameBindingCanRetryACommitThatNeverReachedTheServer() = runBoundedIntegrationTest<Unit> {
        val model = SignedHistoryRecord
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(store) }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            LoopbackRemoteFaultProxy(port).use { proxy ->
                val client = RemoteDataStore.connect(RemoteStoreConfig(proxy.baseUrl))
                try {
                    val values = model.create { value with -9 }
                    val key = model.key(values)
                    val tx = client.beginTransaction()
                    tx.execute(model.add(key to values))
                    val lost = proxy.dropNextExecuteBeforeForwarding()
                    assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
                    assertTrue(withTimeout(12_000) { lost.await() }.isNotEmpty())
                    assertTrue(store.execute(model.get(key)).values.isEmpty())

                    val retry = proxy.observeNextSuccessfulExecute()
                    val confirmed = tx.resolveCommit()
                    assertEquals(TransactionStatus.Committed, confirmed.status)
                    assertTrue(withTimeout(12_000) { retry.await() }.isNotEmpty())
                    assertEquals(confirmed, tx.resolveCommit())
                    assertEquals(listOf(confirmed.version), store.execute(model.getChanges(key)).changes.single().changes.map { it.version })
                } finally {
                    client.close()
                }
            }
        } finally {
            server.stop(0, 1000)
            store.close()
        }
    }

    @Test
    fun concurrentResolutionSeparatesDurableAndMissingReceiptsAfterRestart() = runBoundedIntegrationTest<Unit> {
        val model = SignedHistoryRecord
        val origin = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val original = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(origin) }.start(wait = false)
        try {
            val port = original.engine.resolvedConnectors().single().port
            LoopbackRemoteFaultProxy(port).use { proxy ->
                val client = RemoteDataStore.connect(RemoteStoreConfig(proxy.baseUrl))
                try {
                    val keys = (1..3).map { id ->
                        model.key(ByteArray(16).apply {
                            this[6] = 0x40
                            this[8] = 0x80.toByte()
                            this[15] = id.toByte()
                        })
                    }
                    val transactions = keys.mapIndexed { index, key ->
                        val tx = client.beginTransaction()
                        tx.execute(model.add(key to model.create { value with index + 10 }))
                        val dropped = if (index == 2) proxy.dropNextExecuteBeforeForwarding()
                        else proxy.observeNextExecute(dropResponse = true)
                        assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
                        assertTrue(withTimeout(12_000) { dropped.await() }.isNotEmpty())
                        tx
                    }
                    val before = origin.execute(model.get(*keys.toTypedArray())).values
                    assertEquals(keys.take(2), before.map { it.key })
                    original.stop(0, 1000)
                    val replacement = embeddedServer(ServerCIO, host = "127.0.0.1", port = port) {
                        remoteStoreModule(origin)
                    }.start(wait = false)
                    try {
                        replacement.engine.resolvedConnectors()
                        val receipts = transactions.map { tx -> async { tx.resolveCommit() } }.awaitAll()
                        assertEquals(
                            listOf(TransactionStatus.Committed, TransactionStatus.Committed, TransactionStatus.OutcomeUnknown),
                            receipts.map { it.status },
                        )
                        assertEquals(before.map { it.lastVersion }, receipts.take(2).map { it.version })
                        assertEquals(before, origin.execute(model.get(*keys.toTypedArray())).values)
                        for (row in before) {
                            val revisions = origin.execute(model.getChanges(row.key)).changes.single().changes
                            assertEquals(listOf(row.lastVersion), revisions.map { it.version })
                        }
                    } finally {
                        replacement.stop(0, 1000)
                    }
                } finally {
                    client.close()
                }
            }
        } finally {
            original.stop(0, 1000)
            origin.close()
        }
    }

    @Test
    fun receiptLookupRechecksTransactionAuthorizationAfterRestart() = runBoundedIntegrationTest<Unit> {
        val model = SignedHistoryRecord
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val allowAdd = AtomicBoolean(true)
        val config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer {
            it.requestType != RequestType.Add || allowAdd.get()
        })
        val original = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            remoteStoreModule(store, config)
        }.start(wait = false)
        try {
            val port = original.engine.resolvedConnectors().single().port
            LoopbackRemoteFaultProxy(port).use { proxy ->
                val client = RemoteDataStore.connect(RemoteStoreConfig(proxy.baseUrl))
                try {
                    val values = model.create { value with -9 }
                    val key = model.key(values)
                    val tx = client.beginTransaction()
                    tx.execute(model.add(key to values))
                    val lost = proxy.observeNextExecute(dropResponse = true)
                    assertEquals(TransactionStatus.OutcomeUnknown, tx.commit().status)
                    val originalReceipt = withTimeout(12_000) { lost.await() }
                    original.stop(0, 1000)
                    allowAdd.set(false)

                    val replacement = embeddedServer(ServerCIO, host = "127.0.0.1", port = port) {
                        remoteStoreModule(store, config)
                    }.start(wait = false)
                    try {
                        replacement.engine.resolvedConnectors()
                        val denied = tx.resolveCommit()
                        assertEquals(TransactionStatus.OutcomeUnknown, denied.status)
                        assertTrue(denied.responses.isEmpty())

                        allowAdd.set(true)
                        val reply = proxy.observeNextSuccessfulExecute(RemoteStoreProtocol.transactionReceiptPath)
                        assertEquals(TransactionStatus.Committed, tx.resolveCommit().status)
                        assertContentEquals(originalReceipt, withTimeout(12_000) { reply.await() })
                        assertEquals(1, store.execute(model.getChanges(key)).changes.single().changes.size)
                    } finally {
                        replacement.stop(0, 1000)
                    }
                } finally {
                    client.close()
                }
            }
        } finally {
            original.stop(0, 1000)
            store.close()
        }
    }

    @Test
    fun restartRejectsStaleSchemaAcrossRemoteDataRoutes() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedHistoryRecord), keepAllVersions = true)
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to UnsignedHistoryRecord), keepAllVersions = true)
        val original = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(source) }.start(wait = false)
        val client = HttpClient(CIO) { defaultRequest { header(HttpHeaders.Connection, "close") } }
        try {
            val port = original.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig("http://127.0.0.1:$port", httpClient = client))
            try {
                var dropAcknowledgement = true
                val connection = object : IsDataStore by remote, TransactionalDataStore by remote {
                    override suspend fun executeTransaction(request: TransactionRequest) =
                        remote.executeTransaction(request).also { response ->
                            if (request.commit && dropAcknowledgement) {
                                assertEquals(TransactionStatus.Committed, response.status)
                                dropAcknowledgement = false
                                error("Lost acknowledgement")
                            }
                        }
                }
                val transaction = connection.beginTransaction()
                transaction.execute(SignedHistoryRecord.add(SignedHistoryRecord.create { value with -9 }))
                assertEquals(TransactionStatus.OutcomeUnknown, transaction.commit().status)

                original.stop(0, 1000)
                val replacement = embeddedServer(ServerCIO, host = "127.0.0.1", port = port) {
                    remoteStoreModule(target)
                }.start(wait = false)
                try {
                    replacement.engine.resolvedConnectors()
                    val recovery = transaction.resolveCommit()
                    assertEquals(TransactionStatus.OutcomeUnknown, recovery.status)
                    assertTrue(recovery.message.orEmpty().contains("HTTP 409 Conflict"))

                    val values = SignedHistoryRecord.create { value with -4 }
                    val key = SignedHistoryRecord.key(values)
                    val record = DataObjectVersionedChange<IsRootDataModel>(key, changes = listOf(
                        VersionedChanges(10uL, listOf(ObjectCreate) + values.toChanges()),
                    ))
                    val update = UpdateResponse<IsRootDataModel>(SignedHistoryRecord, InitialChangesUpdate(11uL, listOf(record)))
                    val restoreError = assertFailsWith<RemoteHttpStatusException> {
                        remote.restoreVersion(RestoreVersionRequest(listOf(update)))
                    }
                    assertEquals(HttpStatusCode.Conflict, restoreError.status)
                    val replicationError = assertFailsWith<RemoteHttpStatusException> {
                        remote.processUpdate(UpdateResponse(SignedHistoryRecord, AdditionUpdate(key, 10uL, 10uL, 0, false, values)))
                    }
                    assertEquals(HttpStatusCode.Conflict, replicationError.status)
                    val writeError = assertFailsWith<RemoteHttpStatusException> {
                        remote.execute(SignedHistoryRecord.add(key to values))
                    }
                    assertEquals(HttpStatusCode.Conflict, writeError.status)
                    val snapshotError = assertFailsWith<RemoteHttpStatusException> { remote.captureSnapshotVersion() }
                    assertEquals(HttpStatusCode.Conflict, snapshotError.status)
                    val targetError = assertFailsWith<RemoteHttpStatusException> {
                        remote.verifyEmptyRestoreTarget(SignedHistoryRecord)
                    }
                    assertEquals(HttpStatusCode.Conflict, targetError.status)
                    assertTrue(target.execute(UnsignedHistoryRecord.scan(allowTableScan = true)).values.isEmpty())
                    val targetKey = UnsignedHistoryRecord.key(key.bytes)
                    target.execute(UnsignedHistoryRecord.add(targetKey to UnsignedHistoryRecord.create { value with 8u }))
                    val flowError = assertFailsWith<RemoteHttpStatusException> {
                        remote.executeFlow(SignedHistoryRecord.get(key)).first()
                    }
                    assertEquals(HttpStatusCode.Conflict, flowError.status)
                    val readError = assertFailsWith<RemoteHttpStatusException> {
                        remote.execute(SignedHistoryRecord.get(key))
                    }
                    assertEquals(HttpStatusCode.Conflict, readError.status)
                    val refreshed = RemoteDataStore.connect(RemoteStoreConfig("http://127.0.0.1:$port", httpClient = client))
                    try {
                        val opening = assertIs<InitialValuesUpdate<UnsignedHistoryRecord>>(
                            refreshed.executeFlow(UnsignedHistoryRecord.get(targetKey)).first(),
                        )
                        assertEquals(8u, opening.values.single().values { value })
                    } finally { refreshed.close() }
                } finally { replacement.stop(0, 1000) }
            } finally { remote.close() }
        } finally {
            client.close()
            original.stop(0, 1000)
            source.close()
            target.close()
        }
    }

    @Test
    fun stateEndpointRejectsUnknownNestedFieldsBeforeReplay() = runBoundedIntegrationTest {
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to OldRemoteRestoreSchema))
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(target) }.start(wait = false)
        val client = HttpClient(CIO)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val schema = requireNotNull(client.get("http://127.0.0.1:$port${RemoteStoreProtocol.infoPath}")
                .headers[RemoteStoreProtocol.stateSchemaHeader])
            val values = NewRemoteRestoreSchema.create {
                objects with mapOf("record" to NewRemoteRestoreLeaf.create { value with "known"; additional with "must survive" })
            }
            @Suppress("UNCHECKED_CAST")
            val record = ValuesWithMetaData<IsRootDataModel>(NewRemoteRestoreSchema.key(values), values as Values<IsRootDataModel>, 10uL, 10uL, false)
            val bytes = encodeStateRestoreBatch(NewRemoteRestoreSchema, DataStoreStateBackupChunk(NewRemoteRestoreSchema.Meta.name, listOf(record)))
            val response = client.post("http://127.0.0.1:$port${RemoteStoreProtocol.stateRestorePath}") {
                header(HttpHeaders.ContentType, RemoteStoreProtocol.stateArchiveContentType)
                header(RemoteStoreProtocol.valueStorageFormatHeader, StorageFormat.CURRENT.toString())
                header(RemoteStoreProtocol.stateSchemaHeader, schema)
                setBody(bytes)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(target.execute(OldRemoteRestoreSchema.scan(allowTableScan = true)).values.isEmpty())
        } finally { client.close(); server.stop(100, 500); target.close() }
    }

    @Test
    fun boundWriteRoutesRejectUnknownFieldsBeforeLosingData() = runBoundedIntegrationTest<Unit> {
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to OldRemoteRestoreSchema))
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(target) }.start(wait = false)
        val client = HttpClient(CIO)
        try {
            val url = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}"
            val schema = requireNotNull(client.get(url + RemoteStoreProtocol.infoPath).headers[RemoteStoreProtocol.stateSchemaHeader])
            val model = NewRemoteRestoreSchema
            val values = model.create {
                objects with mapOf("record" to NewRemoteRestoreLeaf.create { value with "known"; additional with "must survive" })
            }
            fun context() = RequestContext(DefinitionsContext(mutableMapOf(model.Meta.name to DataModelReference(model))), model)
            val requests = RemoteStoreCodec.encode(Requests.Serializer, Requests(model.add(values)), context())
            val update = UpdateResponse(model, AdditionUpdate(model.key(values), 10uL, 10uL, 0, false, values))
            val replication = RemoteStoreCodec.encode(UpdateResponse.Serializer, update, context())
            for ((path, type, payload) in listOf(
                Triple(RemoteStoreProtocol.executePath, RemoteStoreProtocol.schemaBoundRequestContentType, requests),
                Triple(RemoteStoreProtocol.processUpdatePath, RemoteStoreProtocol.schemaBoundUpdateContentType, replication),
            )) {
                val response = client.post(url + path) {
                    header(HttpHeaders.ContentType, type)
                    header(RemoteStoreProtocol.stateSchemaHeader, schema)
                    header(RemoteStoreProtocol.valueStorageFormatHeader, StorageFormat.CURRENT.toString())
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, path)
            }
            assertTrue(target.execute(OldRemoteRestoreSchema.scan(allowTableScan = true)).values.isEmpty())
        } finally { client.close(); server.stop(0, 1000); target.close() }
    }

    @Test
    fun restoreEndpointRejectsUnknownNestedFieldsBeforeReplay() = runBoundedIntegrationTest {
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to OldRemoteRestoreSchema), keepAllVersions = true)
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(target) }.start(wait = false)
        val client = HttpClient(CIO)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val schema = requireNotNull(client.get("http://127.0.0.1:$port${RemoteStoreProtocol.infoPath}")
                .headers[RemoteStoreProtocol.stateSchemaHeader])
            val values = NewRemoteRestoreSchema.create {
                objects with mapOf("record" to NewRemoteRestoreLeaf.create { value with "known"; additional with "must survive" })
            }
            val record = DataObjectVersionedChange<IsRootDataModel>(NewRemoteRestoreSchema.key(values), changes = listOf(
                VersionedChanges(10uL, listOf(ObjectCreate) + values.toChanges()),
            ))
            val update = UpdateResponse(NewRemoteRestoreSchema, InitialChangesUpdate(11uL, listOf(record)))
            val context = RequestContext(DefinitionsContext(mutableMapOf(NewRemoteRestoreSchema.Meta.name to DataModelReference(NewRemoteRestoreSchema))), NewRemoteRestoreSchema)
            val payload = RemoteStoreCodec.encode(LegacyRestoreVersion.Serializer, LegacyRestoreVersion(listOf(update)), context)
            val response = client.post("http://127.0.0.1:$port${RemoteStoreProtocol.restoreVersionPath}") {
                header(HttpHeaders.ContentType, RemoteStoreProtocol.schemaBoundUpdateContentType)
                header(RemoteStoreProtocol.stateSchemaHeader, schema)
                header(RemoteStoreProtocol.valueStorageFormatHeader, StorageFormat.CURRENT.toString())
                setBody(payload)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(target.execute(OldRemoteRestoreSchema.scan(allowTableScan = true)).values.isEmpty())
        } finally {
            client.close()
            server.stop(500, 500)
            target.close()
        }
    }
}

private object OldRemoteRestoreLeaf : DataModel<OldRemoteRestoreLeaf>() {
    val value by string(1u)
}
private object NewRemoteRestoreLeaf : DataModel<NewRemoteRestoreLeaf>() {
    val value by string(1u)
    val additional by string(2u, required = false)
}
private object OldRemoteRestoreSchema : RootDataModel<OldRemoteRestoreSchema>(name = "RemoteRestoreSchema") {
    val objects by map(1u, keyDefinition = StringDefinition(), valueDefinition = EmbeddedValuesDefinition(dataModel = { OldRemoteRestoreLeaf }))
}
private object NewRemoteRestoreSchema : RootDataModel<NewRemoteRestoreSchema>(name = "RemoteRestoreSchema", version = Version(1, 1)) {
    val objects by map(1u, keyDefinition = StringDefinition(), valueDefinition = EmbeddedValuesDefinition(dataModel = { NewRemoteRestoreLeaf }))
}

private object SignedHistoryRecord : RootDataModel<SignedHistoryRecord>(name = "HistoryRestoreSchemaRecord") {
    val value by number(1u, type = SInt32)
}

private object UnsignedHistoryRecord : RootDataModel<UnsignedHistoryRecord>(name = "HistoryRestoreSchemaRecord") {
    val value by number(1u, type = UInt32)
}
