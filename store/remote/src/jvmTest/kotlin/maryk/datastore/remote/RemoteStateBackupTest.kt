package maryk.datastore.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponseContainer
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt32
import maryk.core.properties.types.Key
import maryk.core.models.migration.StorageFormat
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.requests.RequestType
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.DataStoreStateBackupChunk
import maryk.datastore.shared.DataStoreBackupChunk
import maryk.datastore.shared.DataStoreBackupManifest
import maryk.datastore.shared.DataStoreBackupWriter
import maryk.datastore.shared.DataStoreStateBackupManifest
import maryk.datastore.shared.DataStoreStateBackupReader
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.DataStoreStateBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.HistoryBackupCoverage
import maryk.datastore.shared.RestoreTargetAbsenceVerifier
import maryk.datastore.shared.RestoreTargetKeysTransportCodec
import maryk.datastore.shared.StateBackupArchiveWriter
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.shared.backup
import maryk.datastore.shared.backupState
import maryk.datastore.shared.restore
import maryk.datastore.shared.restoreState
import maryk.datastore.test.AtomicRestoreBackup
import maryk.datastore.test.DataStoreStateBackupTest
import maryk.datastore.test.SerializedStateBackup
import maryk.datastore.test.StateAllocationRecord
import maryk.datastore.test.assertHistoryAllocationRoundTrip
import maryk.datastore.test.assertSameRequestAllocationWatermark
import maryk.datastore.test.stateBackupModels
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteStateBackupTest {
    @Test
    fun cancellationAtVerifiedEndOfStreamSkipsWriterCompletion() = runBoundedIntegrationTest<Unit> {
        val frames = mutableListOf<ByteArray>()
        val archive = StateBackupArchiveWriter(emptyMap(), { frames += it }, {})
        archive.begin(DataStoreStateBackupManifest(emptyList(), emptyMap()))
        archive.complete()
        val bytes = frames.reduce(ByteArray::plus)
        val client = HttpClient(MockEngine {
            respond(RemoteStoreCodec.lengthPrefix(bytes.size) + bytes, headers = headersOf(
                HttpHeaders.ContentType to listOf(RemoteStoreProtocol.stateStreamContentType),
                RemoteStoreProtocol.stateSchemaHeader to listOf("test-schema"),
            ))
        })
        try {
            lateinit var capture: Job
            var readEndOfStream = false
            client.responsePipeline.intercept(HttpResponsePipeline.After) {
                val channel = subject.response as? ByteReadChannel ?: return@intercept
                val observed = object : ByteReadChannel by channel {
                    override val closedCause: Throwable? get() {
                        if (channel.isClosedForRead) {
                            readEndOfStream = true
                            capture.cancel()
                        }
                        return channel.closedCause
                    }
                }
                proceedWith(HttpResponseContainer(subject.expectedType, observed))
            }
            var completed = false
            val writer = object : DataStoreStateBackupWriter {
                override suspend fun begin(manifest: DataStoreStateBackupManifest) = Unit
                override suspend fun write(chunk: DataStoreStateBackupChunk) = error("The archive is empty")
                override suspend fun complete() { completed = true }
            }
            capture = launch(start = CoroutineStart.LAZY) {
                receiveStateBackup(client.prepareGet("http://localhost/archive"), "test-schema", emptyMap(), writer)
            }
            capture.join()

            assertTrue(readEndOfStream)
            assertTrue(capture.isCancelled)
            assertFalse(completed)
        } finally {
            client.close()
        }
    }

    @Test
    fun stateRestoreRejectsAnIncompatibleRecordBeforeWriting() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SignedStateRecord))
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to UnsignedStateRecord))
        try {
            source.execute(SignedStateRecord.add(SignedStateRecord.create { value with -4 }))
            @Suppress("UNCHECKED_CAST")
            val records = source.execute(SignedStateRecord.scan(allowTableScan = true)).values as
                List<ValuesWithMetaData<IsRootDataModel>>
            withRemote(target) { remote, _, _ ->
                assertFailsWith<RequestException> { remote.restoreStateVersion(SignedStateRecord, records, emptyMap()) }
                assertTrue(target.execute(UnsignedStateRecord.scan(allowTableScan = true)).values.isEmpty())
            }
        } finally { source.close(); target.close() }
    }

    @Test
    fun stateRestoreRefusesAnUnverifiedServerBeforeReadingTheArchive() = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val legacy = object : IsDataStore by target, StateBackupDataStore by target {
            override val supportsRestoreTargetEmptiness = false
        }
        val archive = object : DataStoreStateBackupReader {
            override val manifest = DataStoreStateBackupManifest(listOf(model.Meta.name), mapOf(model.Meta.name to model.Meta.version.major))
            override suspend fun read(consumer: suspend (DataStoreStateBackupChunk) -> Unit) = error("Restore opened an unverified archive")
        }
        try {
            withRemote(legacy) { remote, _, _ ->
                assertTrue(remote.supportsStateBackup)
                assertFalse(remote.supportsRestoreTargetEmptiness)
                assertFailsWith<RequestException> { remote.restoreState(archive) }
            }
        } finally { target.close() }
    }

    @Test
    fun emptyRestoreTargetVerificationUsesScanAuthorization() = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val target = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        try {
            val config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer { it.requestType != RequestType.Scan })
            withRemote(target, config) { remote, _, _ ->
                assertTrue(remote.supportsRestoreTargetEmptiness)
                val error = assertFailsWith<IllegalStateException> { remote.verifyEmptyRestoreTarget(model) }
                assertTrue(error.message.orEmpty().contains("HTTP 403"), error.message)
            }
        } finally { target.close() }
    }

    @Test
    fun restoreTargetVerificationAuthorizesTheModelAndBoundsTheKeyBatch() = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val key = Key<IsRootDataModel>(ByteArray(model.Meta.keyByteSize))
        val calls = mutableListOf<List<Key<IsRootDataModel>>>()
        val backing = object : RestoreTargetAbsenceVerifier, IsDataStore by source {
            override val restoreTargetAbsenceVerifier get() = this
            override suspend fun verifyRestoreTargetAbsence(model: IsRootDataModel, keys: List<Key<IsRootDataModel>>) {
                assertEquals(SimpleMarykModel, model)
                calls += keys
            }
        }
        try {
            suspend fun postKeys(client: HttpClient, baseUrl: String, bytes: ByteArray) =
                client.post("$baseUrl${RemoteStoreProtocol.restoreTargetAbsencePath}?model=${model.Meta.name}") {
                    header(HttpHeaders.ContentType, RemoteStoreProtocol.restoreTargetKeysContentType)
                    setBody(bytes)
                }.status

            for (denied in listOf(RequestType.Get, RequestType.Add)) {
                val config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer { it.requestType != denied })
                withRemote(backing, config) { _, client, url ->
                    assertEquals(HttpStatusCode.Forbidden, postKeys(client, url, key.bytes))
                }
            }
            withRemote(backing) { _, client, url ->
                assertEquals(HttpStatusCode.BadRequest, postKeys(client, url, key.bytes.copyOf(key.size - 1)))
                val tooMany = ByteArray(key.size * (RestoreTargetKeysTransportCodec.MAX_KEYS + 1))
                assertEquals(HttpStatusCode.PayloadTooLarge, postKeys(client, url, tooMany))
                assertTrue(calls.isEmpty())
                assertEquals(HttpStatusCode.OK, postKeys(client, url, key.bytes))
                assertEquals(listOf(key), calls.single())
            }
        } finally { source.close() }
    }

    @Test
    fun closingRemoteCancelsPendingRestoreTargetVerification() = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model), keepAllVersions = true)
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val backing = object : RestoreTargetAbsenceVerifier, IsDataStore by source {
            override val restoreTargetAbsenceVerifier get() = this
            override suspend fun verifyRestoreTargetAbsence(model: IsRootDataModel, keys: List<Key<IsRootDataModel>>) {
                entered.complete(Unit)
                try { awaitCancellation() } finally { released.complete(Unit) }
            }
        }
        try {
            withRemote(backing) { remote, _, _ ->
                val key = Key<IsRootDataModel>(ByteArray(model.Meta.keyByteSize))
                val check = async { runCatching { remote.verifyRestoreTargetAbsence(model, listOf(key)) } }
                withTimeout(5_000) { entered.await() }
                remote.close()
                assertTrue(withTimeout(5_000) { check.await() }.isFailure)
                withTimeout(5_000) { released.await() }
            }
        } finally { source.close() }
    }

    @Test
    fun historyExportDoesNotBypassTheBackingStoresCoverageCheck() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel), keepAllVersions = true)
        var checkedCutoff: ULong? = null
        var inconsistent = true
        val backing = object : HistoryBackupCoverage, IsDataStore by source {
            override suspend fun verifyHistoryBackupCoverage(model: IsRootDataModel, toVersion: ULong) {
                assertEquals(SimpleMarykModel, model)
                checkedCutoff = toVersion
                if (inconsistent) throw StorageException("Missing primary evidence")
            }
        }
        try {
            withRemote(backing) { remote, _, _ ->
                assertTrue(remote.supportsHistoryBackupCoverage)
                var completed = false
                val writer = object : DataStoreBackupWriter {
                    override suspend fun begin(manifest: DataStoreBackupManifest) = Unit
                    override suspend fun write(chunk: DataStoreBackupChunk) = Unit
                    override suspend fun complete() { completed = true }
                }
                val result = assertFailsWith<IllegalStateException> {
                    remote.backup(writer, snapshotVersion = 10uL)
                }
                assertTrue(result.message.orEmpty().contains("HTTP 409"), result.message)
                assertEquals(9uL, checkedCutoff)
                assertFalse(completed, "Remote backup published despite the backing store's coverage failure")
                inconsistent = false
                remote.backup(writer, snapshotVersion = 11uL)
                assertEquals(10uL, checkedCutoff)
                assertTrue(completed)
            }
            for (denied in listOf(RequestType.Scan, RequestType.GetChanges)) {
                checkedCutoff = null
                val config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer { it.requestType != denied })
                withRemote(backing, config) { remote, _, _ ->
                    val error = assertFailsWith<IllegalStateException> {
                        remote.verifyHistoryBackupCoverage(SimpleMarykModel, 9uL)
                    }
                    assertTrue(error.message.orEmpty().contains("HTTP 403"), error.message)
                    assertEquals(null, checkedCutoff)
                }
            }
        } finally { source.close() }
    }

    @Test
    fun closingRemoteCancelsItsPendingHistoryCoverageCheck() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel), keepAllVersions = true)
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val backing = object : HistoryBackupCoverage, IsDataStore by source {
            override suspend fun verifyHistoryBackupCoverage(model: IsRootDataModel, toVersion: ULong) {
                entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    released.complete(Unit)
                }
            }
        }
        try {
            withRemote(backing) { remote, _, _ ->
                val check = async { runCatching { remote.verifyHistoryBackupCoverage(SimpleMarykModel, 9uL) } }
                withTimeout(5_000) { entered.await() }
                remote.close()
                assertTrue(withTimeout(5_000) { check.await() }.isFailure)
                withTimeout(5_000) { released.await() }
            }
        } finally { source.close() }
    }

    @Test
    fun sameRequestKeepsIssuedWatermark() = runBoundedIntegrationTest<Unit> {
        for (history in listOf(false, true)) {
            val store = InMemoryDataStore.open(
                dataModelsById = mapOf(1u to StateAllocationRecord), keepAllVersions = history
            )
            try {
                withRemote(store) { remote, _, _ -> assertSameRequestAllocationWatermark(remote) }
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun historyAllocationMetadataSurvivesRemoteExportAndRestore() = runBoundedIntegrationTest<Unit> {
        val models = mapOf(1u to StateAllocationRecord)
        val source = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        val target = InMemoryDataStore.open(dataModelsById = mapOf(11u to StateAllocationRecord), keepAllVersions = true)
        try {
            withRemote(source) { remoteSource, _, _ ->
                withRemote(target) { remoteTarget, _, _ ->
                    assertHistoryAllocationRoundTrip(remoteSource, remoteTarget)
                }
            }
        } finally {
            source.close()
            target.close()
        }
    }

    @Test
    fun streamsStateAndRestoresSeveralBatchesOfTheSameModel() = runBoundedIntegrationTest<Unit> {
        for (history in listOf(false, true)) {
            val source = InMemoryDataStore.open(dataModelsById = stateBackupModels, keepAllVersions = history)
            val target = InMemoryDataStore.open(dataModelsById = stateBackupModels.mapKeys { it.key + 10u })
            try {
                withRemote(source) { remoteSource, _, _ ->
                    withRemote(target) { remoteTarget, _, _ ->
                        assertTrue(remoteSource.supportsStateBackup)
                        DataStoreStateBackupTest(remoteSource, remoteTarget).restoresStateWithoutHistory()
                    }
                }
            } finally { source.close(); target.close() }
        }
    }

    @Test
    fun olderServersRefuseStateBeforeStartingTheWriter() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = stateBackupModels)
        try {
            val olderStore = object : IsDataStore by source {}
            withRemote(olderStore) { remote, _, _ ->
                assertFalse(remote.supportsStateBackup)
                val fixture = SerializedStateBackup(remote)
                assertFailsWith<RequestException> { remote.backupState(fixture) }
                assertTrue(fixture.chunks.isEmpty())
                assertFalse(fixture.completed)
            }
        } finally { source.close() }
    }

    @Test
    fun authorizesEveryExportModelBeforeSendingTheManifest() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = stateBackupModels)
        var began = false
        val config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer {
            it.operation != RemoteStoreOperation.StateBackup || it.modelName == SimpleMarykModel.Meta.name
        })
        try {
            withRemote(source, config) { remote, _, _ ->
                assertFailsWith<IllegalStateException> {
                    remote.backupState(object : DataStoreStateBackupWriter {
                        override suspend fun begin(manifest: DataStoreStateBackupManifest) { began = true }
                        override suspend fun write(chunk: DataStoreStateBackupChunk) = Unit
                        override suspend fun complete() = Unit
                    })
                }
                assertFalse(began)
            }
        } finally { source.close() }
    }

    @Test
    fun permissionRevokedAfterTheLastChunkPreventsArchiveCompletion() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val permissionRevoked = CompletableDeferred<Unit>()
        val config = RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer {
            it.operation != RemoteStoreOperation.StateBackup || !permissionRevoked.isCompleted
        })
        val served = object : IsDataStore by source, StateBackupDataStore by source {
            override suspend fun writeStateBackup(writer: DataStoreStateBackupWriter, options: DataStoreStateBackupOptions): DataStoreStateBackupManifest =
                source.writeStateBackup(object : DataStoreStateBackupWriter by writer {
                    override suspend fun complete() {
                        permissionRevoked.complete(Unit)
                        writer.complete()
                    }
                }, options)
        }
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "last visible record" }))
            withRemote(served, config) { remote, _, _ ->
                val fixture = SerializedStateBackup(remote)
                assertFails { remote.backupState(fixture) }
                assertTrue(permissionRevoked.isCompleted)
                assertFalse(fixture.completed)
            }
        } finally { source.close() }
    }

    @Test
    fun validatesCompletionAndPermissionsBeforeAnyRemoteStateMutation() = runBoundedIntegrationTest<Unit> {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(dataModelsById = models)
        val target = InMemoryDataStore.open(dataModelsById = models)
        try {
            source.execute(SimpleMarykModel.add(
                SimpleMarykModel.create { value with "ha state batch one" },
                SimpleMarykModel.create { value with "ha state batch two" },
            ))
            @Suppress("UNCHECKED_CAST")
            val records = source.execute(SimpleMarykModel.scan(allowTableScan = true)).values as List<ValuesWithMetaData<IsRootDataModel>>
            val chunk = DataStoreStateBackupChunk(SimpleMarykModel.Meta.name, listOf(records.first()))
            val valid = encodeStateRestoreBatch(SimpleMarykModel, chunk)
            withRemote(target) { _, client, url ->
                assertEquals(HttpStatusCode.Conflict, postBatch(client, url, valid, schema = "stale"))
                assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
                for (invalid in listOf(valid.copyOf(valid.size - 1), valid + byteArrayOf(1), valid.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })) {
                    assertEquals(HttpStatusCode.BadRequest, postBatch(client, url, invalid))
                    assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
                }
                // Two complete chunks are not one atomic restore request.
                val frames = mutableListOf<ByteArray>()
                val writer = StateBackupArchiveWriter(models, { frames += it }, {})
                writer.begin(DataStoreStateBackupManifest(listOf(SimpleMarykModel.Meta.name), mapOf(SimpleMarykModel.Meta.name to SimpleMarykModel.Meta.version.major)))
                writer.write(chunk)
                writer.write(chunk.copy(records = listOf(records.last())))
                writer.complete()
                assertEquals(HttpStatusCode.BadRequest, postBatch(client, url, frames.reduce { a, b -> a + b }))
                assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
            }
            for (operation in listOf(RemoteStoreOperation.StateRestore, RemoteStoreOperation.ProcessUpdate)) {
                withRemote(target, RemoteStoreServerConfig(authorizer = RemoteStoreAuthorizer { it.operation != operation })) { _, client, url ->
                    assertEquals(HttpStatusCode.Forbidden, postBatch(client, url, valid))
                    assertTrue(target.execute(SimpleMarykModel.scan(allowTableScan = true)).values.isEmpty())
                }
            }
        } finally { source.close(); target.close() }
    }

    @Test
    fun clientCloseCancelsStateOperationsWithoutClosingAnApplicationOwnedHttpClient() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = stateBackupModels)
        val entered = CompletableDeferred<Unit>()
        try {
            withRemote(source) { remote, client, url ->
                val capture = async {
                    runCatching { remote.backupState(object : DataStoreStateBackupWriter {
                        override suspend fun begin(manifest: DataStoreStateBackupManifest) { entered.complete(Unit); awaitCancellation() }
                        override suspend fun write(chunk: DataStoreStateBackupChunk) = Unit
                        override suspend fun complete() = error("Cancelled export was completed")
                    }) }
                }
                entered.await()
                remote.close()
                assertTrue(withTimeout(5_000) { capture.await() }.isFailure)
                assertEquals(HttpStatusCode.OK, client.get(url + RemoteStoreProtocol.infoPath).status)
            }
        } finally { source.close() }
    }

    @Test
    fun writerFailureCancelsTheServerCaptureAndReleasesSourceWrites() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = stateBackupModels)
        source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha cancellation" }))
        val finished = CompletableDeferred<Unit>()
        val served = object : IsDataStore by source, StateBackupDataStore by source {
            override suspend fun writeStateBackup(writer: DataStoreStateBackupWriter, options: DataStoreStateBackupOptions): DataStoreStateBackupManifest {
                try {
                    return source.writeStateBackup(object : DataStoreStateBackupWriter by writer {
                        override suspend fun write(chunk: DataStoreStateBackupChunk) {
                            writer.write(chunk)
                            awaitCancellation()
                        }
                    }, options)
                } finally { finished.complete(Unit) }
            }
        }
        try {
            withRemote(served) { remote, _, _ ->
                assertFails { remote.backupState(object : DataStoreStateBackupWriter {
                    override suspend fun begin(manifest: DataStoreStateBackupManifest) = Unit
                    override suspend fun write(chunk: DataStoreStateBackupChunk) = error("Destination failed")
                    override suspend fun complete() = error("Failed export was completed")
                }) }
                withTimeout(5_000) { finished.await() }
                withTimeout(5_000) { source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha source is usable" })) }
            }
        } finally { source.close() }
    }

    @Test
    fun streamedCaptureHoldsAdmissionUntilCancellationAndThenReleasesIt() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = stateBackupModels)
        val entered = CompletableDeferred<Unit>()
        val received = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val served = object : IsDataStore by source, StateBackupDataStore by source {
            override suspend fun writeStateBackup(writer: DataStoreStateBackupWriter, options: DataStoreStateBackupOptions): DataStoreStateBackupManifest {
                try {
                    return source.writeStateBackup(object : DataStoreStateBackupWriter by writer {
                        override suspend fun begin(manifest: DataStoreStateBackupManifest) {
                            writer.begin(manifest)
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                    }, options)
                } finally { finished.complete(Unit) }
            }
        }
        try {
            withRemote(served, limits = RemoteStoreServerLimits(maxConcurrentCalls = 1)) { remote, client, url ->
                val capture = async { runCatching {
                    val fixture = SerializedStateBackup(remote)
                    remote.backupState(object : DataStoreStateBackupWriter by fixture {
                        override suspend fun begin(manifest: DataStoreStateBackupManifest) {
                            fixture.begin(manifest)
                            received.complete(Unit)
                        }
                    })
                } }
                entered.await()
                received.await()
                assertEquals(HttpStatusCode.ServiceUnavailable, client.get(url + RemoteStoreProtocol.infoPath).status)
                capture.cancelAndJoin()
                withTimeout(5_000) { finished.await() }
                withTimeout(5_000) {
                    while (client.get(url + RemoteStoreProtocol.infoPath).status == HttpStatusCode.ServiceUnavailable) delay(10)
                }
                assertEquals(HttpStatusCode.OK, client.get(url + RemoteStoreProtocol.infoPath).status)
            }
        } finally { source.close() }
    }

    @Test
    fun remoteSourceAndTargetAlsoRoundTripHistoryWithANegotiatedSnapshot() = runBoundedIntegrationTest<Unit> {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        val target = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha remote history" }))
            withRemote(source) { remoteSource, _, _ ->
                withRemote(target) { remoteTarget, _, _ ->
                    val backup = AtomicRestoreBackup()
                    remoteSource.backup(backup)
                    assertEquals(1uL, remoteTarget.restore(backup).records)
                    assertEquals(source.execute(SimpleMarykModel.scan(allowTableScan = true)).values, target.execute(SimpleMarykModel.scan(allowTableScan = true)).values)
                }
            }
        } finally { source.close(); target.close() }
    }

    @Test
    fun incompleteStreamsNeverPublishAndInvalidAcknowledgementsFail() = runBoundedIntegrationTest<Unit> {
        val models = mapOf(1u to SimpleMarykModel)
        val source = InMemoryDataStore.open(dataModelsById = models)
        try {
            source.execute(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha truncated export" }))
            val frames = mutableListOf<ByteArray>()
            source.backupState(StateBackupArchiveWriter(models, { frames += it }, {}))
            val bytes = frames.reduce { a, b -> a + b }.let { it.copyOf(it.size - 1) }
            val info = RemoteStoreInfo(RemoteDataStore.collectDefinitions(models.values), listOf(RemoteStoreModelId(1u, SimpleMarykModel.Meta.name)), false, false, false, supportsStateBackup = true)
            val infoBytes = RemoteStoreCodec.encode(RemoteStoreInfo.Serializer, info, DefinitionsConversionContext())
            var stateSchema = "original"
            val client = HttpClient(MockEngine { request ->
                when (request.url.encodedPath) {
                    RemoteStoreProtocol.infoPath -> respond(infoBytes, headers = headersOf(
                        HttpHeaders.ContentType to listOf(RemoteStoreProtocol.contentType),
                        RemoteStoreProtocol.stateSchemaHeader to listOf(stateSchema),
                    ))
                    RemoteStoreProtocol.stateBackupPath -> respond(RemoteStoreCodec.lengthPrefix(bytes.size) + bytes, headers = headersOf(
                        HttpHeaders.ContentType to listOf(RemoteStoreProtocol.stateStreamContentType),
                        RemoteStoreProtocol.stateSchemaHeader to listOf(stateSchema),
                    ))
                    else -> respond(byteArrayOf(), headers = headersOf(HttpHeaders.ContentType, RemoteStoreProtocol.contentType))
                }
            })
            val remote = RemoteDataStore.connect(RemoteStoreConfig("http://localhost:8210", httpClient = client))
            try {
                val fixture = SerializedStateBackup(remote)
                assertFails { remote.backupState(fixture) }
                assertFalse(fixture.completed)
                @Suppress("UNCHECKED_CAST")
                val records = source.execute(SimpleMarykModel.scan(allowTableScan = true)).values as List<ValuesWithMetaData<IsRootDataModel>>
                assertFailsWith<RequestException> { remote.restoreStateVersion(SimpleMarykModel, records, emptyMap()) }
                stateSchema = "replacement"
                var began = false
                assertFailsWith<RequestException> {
                    remote.backupState(object : DataStoreStateBackupWriter by fixture {
                        override suspend fun begin(manifest: DataStoreStateBackupManifest) { began = true }
                    })
                }
                assertFalse(began)
            } finally { remote.close(); client.close() }
        } finally { source.close() }
    }

    private suspend fun postBatch(client: HttpClient, url: String, bytes: ByteArray, schema: String? = null): HttpStatusCode {
        val binding = schema ?: requireNotNull(client.get(url + RemoteStoreProtocol.infoPath).headers[RemoteStoreProtocol.stateSchemaHeader])
        return client.post(url + RemoteStoreProtocol.stateRestorePath) {
            header(HttpHeaders.ContentType, RemoteStoreProtocol.stateArchiveContentType)
            header(RemoteStoreProtocol.valueStorageFormatHeader, StorageFormat.CURRENT.toString())
            header(RemoteStoreProtocol.stateSchemaHeader, binding)
            setBody(bytes)
        }.status
    }

    private suspend fun <T> withRemote(
        store: IsDataStore,
        config: RemoteStoreServerConfig = RemoteStoreServerConfig(),
        limits: RemoteStoreServerLimits = RemoteStoreServerLimits(),
        block: suspend (RemoteDataStore, HttpClient, String) -> T,
    ): T {
        return withRemoteStateStore(store, config, limits, block)
    }
}

private object SignedStateRecord : RootDataModel<SignedStateRecord>(name = "StateSchemaRecord") {
    val value by number(1u, type = SInt32)
}

private object UnsignedStateRecord : RootDataModel<UnsignedStateRecord>(name = "StateSchemaRecord") {
    val value by number(1u, type = UInt32)
}
