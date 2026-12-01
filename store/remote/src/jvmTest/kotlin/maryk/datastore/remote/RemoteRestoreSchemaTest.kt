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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import maryk.core.query.requests.Requests
import maryk.core.query.requests.scan
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.RestoreVersionRequest
import maryk.core.models.migration.StorageFormat
import kotlin.test.Test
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
    fun restartRejectsStaleSchemaAcrossRemoteDataRoutes() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedHistoryRecord), keepAllVersions = true)
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to UnsignedHistoryRecord), keepAllVersions = true)
        val original = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) { remoteStoreModule(source) }.start(wait = false)
        val client = HttpClient(CIO) { defaultRequest { header(HttpHeaders.Connection, "close") } }
        try {
            val port = original.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig("http://127.0.0.1:$port", httpClient = client))
            try {
                original.stop(0, 1000)
                val replacement = embeddedServer(ServerCIO, host = "127.0.0.1", port = port) {
                    remoteStoreModule(target)
                }.start(wait = false)
                try {
                    replacement.engine.resolvedConnectors()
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
