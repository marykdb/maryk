package maryk.datastore.remote

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.models.migration.StorageFormat
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.DefinitionsContext
import maryk.core.query.RequestContext
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.pairs.with
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.Requests
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.shared.DataStoreStateBackupManifest
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.DataStoreStateBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.shared.updates.UpdateListenerOverflowException
import maryk.datastore.shared.updates.UpdateStreamGapException
import maryk.test.models.SimpleMarykModel

class RemoteDisconnectTest {
    @Test
    fun incompletePointOpeningsExhaustReconnectAttempts() =
        assertPointOpeningRetryLimit(completeSecondOpening = false)

    @Test
    fun completePointOpeningRestoresReconnectAttempts() =
        assertPointOpeningRetryLimit(completeSecondOpening = true)

    private fun assertPointOpeningRetryLimit(completeSecondOpening: Boolean) = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val row = assertIs<AddSuccess<SimpleMarykModel>>(source.execute(
            model.add(model.create { value with "ha point retry" }),
        ).statuses.single())
        val openings = AtomicInteger()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> {
                val updates = source.executeFlow(request)
                return when {
                    openings.incrementAndGet() == 1 || !completeSecondOpening -> updates.take(2)
                    openings.get() == 2 -> updates.take(3)
                    else -> updates
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(served) }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(
                "http://127.0.0.1:$port",
                flowRetryPolicy = RemoteFlowRetryPolicy(maxReconnectAttempts = 1u, initialDelayMillis = 0),
            ))
            try {
                val stream = remote.executeFlow(model.getUpdates(row.key))
                var cache = emptyList<ValuesWithMetaData<SimpleMarykModel>>()
                if (completeSecondOpening) {
                    withTimeout(5_000) {
                        stream.take(8).collect { cache = processUpdateResponse(it, cache) }
                    }
                    assertEquals(3, openings.get())
                    assertEquals(source.execute(model.get(row.key)).values, cache)
                } else {
                    assertFailsWith<RemoteFlowDisconnectedException> {
                        withTimeout(3_000) {
                            stream.collect { cache = processUpdateResponse(it, cache) }
                        }
                    }
                    assertEquals(2, openings.get())
                    assertEquals(emptyList(), cache)
                }
            } finally {
                remote.close()
            }
        } finally {
            server.stop(0, 1_000)
            source.close()
        }
    }

    @Test
    fun pointNetworkRetryPreservesCheckpointAndRecordRevisionWhenResultShrinks() =
        assertPointNetworkRetryPreservesCheckpoint(emptyOnRetry = false)

    @Test
    fun pointNetworkRetryClearsAnEmptyResultWithoutLosingTheCheckpoint() =
        assertPointNetworkRetryPreservesCheckpoint(emptyOnRetry = true)

    private fun assertPointNetworkRetryPreservesCheckpoint(emptyOnRetry: Boolean) = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        suspend fun add(label: String) = assertIs<AddSuccess<SimpleMarykModel>>(source.execute(
            model.add(model.create { value with label }),
        ).statuses.single())
        val older = add("ha older")
        val latest = add("ha latest")
        assertTrue(latest.version > older.version)
        val openings = AtomicInteger()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> {
                val updates = source.executeFlow(request)
                if (openings.incrementAndGet() > 1) return updates
                var deliveredLatest = false
                return updates.takeWhile { update ->
                    if (deliveredLatest) false else {
                        deliveredLatest = update is AdditionUpdate<*> && update.key == latest.key
                        true
                    }
                }.onCompletion { error ->
                    if (error == null) {
                        val removed = if (emptyOnRetry) arrayOf(older.key, latest.key) else arrayOf(latest.key)
                        source.execute(model.delete(*removed, hardDelete = true))
                    }
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(served) }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(
                "http://127.0.0.1:$port",
                flowRetryPolicy = RemoteFlowRetryPolicy(maxReconnectAttempts = 1u, initialDelayMillis = 0),
            ))
            try {
                var cache = emptyList<ValuesWithMetaData<SimpleMarykModel>>()
                var headers = 0
                var resets = 0
                withTimeout(5_000) {
                    remote.executeFlow(model.getUpdates(latest.key, older.key)).takeWhile { update ->
                        cache = processUpdateResponse(update, cache)
                        when (update) {
                            is OrderedKeysUpdate -> headers++
                            is InitialValuesUpdate -> resets++
                            else -> Unit
                        }
                        assertEquals(latest.version, update.version)
                        !(headers == 2 && if (emptyOnRetry) update is InitialValuesUpdate else update is AdditionUpdate)
                    }.collect()
                }
                assertEquals(2, openings.get())
                assertEquals(2, resets)
                assertEquals(source.execute(model.get(latest.key, older.key)).values, cache)
            } finally {
                remote.close()
            }
        } finally {
            server.stop(0, 1_000)
            source.close()
        }
    }

    @Test
    fun orderedScanNetworkRetryRebuildsThePartiallyAppliedCache() =
        assertOrderedScanRetryRemovesPartialCache(removedDuringDisconnect = IntRange.EMPTY, finalKey = 3)

    @Test
    fun orderedScanNetworkRetryPreservesCheckpointAndRecordRevisionWhenResultShrinks() =
        assertOrderedScanRetryRemovesPartialCache(removedDuringDisconnect = 2..3, finalKey = 0)

    @Test
    fun orderedScanNetworkRetryClearsAnEmptyResultWithoutLosingTheCheckpoint() =
        assertOrderedScanRetryRemovesPartialCache(removedDuringDisconnect = 0..3, finalKey = null)

    @Test
    fun ordinaryScanNetworkRetryDoesNotDuplicateAnUnchangedRow() =
        assertOrdinaryScanRetryRebuildsCache(deleteWhileDisconnected = false)

    @Test
    fun ordinaryScanNetworkRetryClearsADeletedRow() =
        assertOrdinaryScanRetryRebuildsCache(deleteWhileDisconnected = true)

    private fun assertOrdinaryScanRetryRebuildsCache(deleteWhileDisconnected: Boolean) = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val row = assertIs<AddSuccess<SimpleMarykModel>>(source.execute(
            model.add(model.create { value with "ha ordinary scan retry" }),
        ).statuses.single())
        val openings = AtomicInteger()
        val retryOpeningSize = CompletableDeferred<Int>()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> {
                val updates = source.executeFlow(request)
                return if (openings.incrementAndGet() == 1) {
                    updates.take(2).onCompletion { error ->
                        if (error == null && deleteWhileDisconnected) source.execute(model.delete(row.key, hardDelete = true))
                    }
                } else {
                    val retry = assertIs<ScanUpdatesRequest<*>>(request)
                    val backendOpeningSize = if (deleteWhileDisconnected) 1 else 2
                    // An ordered retry adds a local cache reset to the backend header and rows.
                    retryOpeningSize.complete(backendOpeningSize + if (retry.orderedKeys != null) 1 else 0)
                    updates
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(served) }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(
                "http://127.0.0.1:$port",
                flowRetryPolicy = RemoteFlowRetryPolicy(maxReconnectAttempts = 1u, initialDelayMillis = 0),
            ))
            try {
                var cache = emptyList<ValuesWithMetaData<SimpleMarykModel>>()
                var headers = 0
                var resets = 0
                var retryFrames = 0
                withTimeout(5_000) {
                    remote.executeFlow(model.scanUpdates(limit = 1u)).takeWhile { update ->
                        if (update is OrderedKeysUpdate && ++headers == 2) {
                            assertEquals(listOf(row.key), cache.map { it.key })
                            assertEquals(0, resets)
                        }
                        if (update is InitialValuesUpdate) resets++
                        cache = processUpdateResponse(update, cache)
                        headers < 2 || ++retryFrames < retryOpeningSize.await()
                    }.collect()
                }
                assertEquals(source.execute(model.scan(limit = 1u, allowTableScan = true)).values, cache)
                assertEquals(2, headers)
                assertEquals(1, resets)
                assertEquals(2, openings.get())
            } finally {
                remote.close()
            }
        } finally {
            server.stop(0, 1_000)
            source.close()
        }
    }

    private fun assertOrderedScanRetryRemovesPartialCache(
        removedDuringDisconnect: IntRange,
        finalKey: Int?,
    ) = runBoundedIntegrationTest<Unit> {
        val model = SimpleMarykModel
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to model))
        val keys = (1..4).map { byte -> model.key(ByteArray(model.Meta.keyByteSize) { byte.toByte() }) }
        val openings = AtomicInteger()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> {
                val updates = source.executeFlow(request)
                if (openings.incrementAndGet() > 1) return updates
                // Close the first HTTP stream after the first entering row, with another row still pending.
                var deliveredEnteringRow = false
                return updates.takeWhile { update ->
                    if (deliveredEnteringRow) false else {
                        deliveredEnteringRow = update is AdditionUpdate<*> && update.key == keys[2]
                        true
                    }
                }.onCompletion { error ->
                    if (error == null && !removedDuringDisconnect.isEmpty()) {
                        source.execute(model.delete(*removedDuringDisconnect.map { keys[it] }.toTypedArray(), hardDelete = true))
                    }
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            remoteStoreModule(served)
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(
                "http://127.0.0.1:$port",
                flowRetryPolicy = RemoteFlowRetryPolicy(maxReconnectAttempts = 1u, initialDelayMillis = 0),
            ))
            try {
                suspend fun addRows(indices: IntRange) {
                    source.execute(model.add(*indices.map { index ->
                        keys[index] to model.create { value with "ha $index" }
                    }.toTypedArray()))
                }
                addRows(0..1)
                val scan = model.scan(allowTableScan = true)
                val declaredCache = source.execute(scan).values
                source.execute(model.delete(keys[1], hardDelete = true))
                addRows(2..3)
                var cache = declaredCache
                var headers = 0
                var resets = 0
                var checkpoint = 0uL
                withTimeout(5_000) {
                    remote.executeFlow(model.scanUpdates(
                        orderedKeys = declaredCache.map { it.key },
                        fromVersion = declaredCache.maxOf { it.lastVersion } + 1uL,
                    )).takeWhile { update ->
                        cache = processUpdateResponse(update, cache)
                        when (update) {
                            is OrderedKeysUpdate -> {
                                if (headers++ == 0) checkpoint = update.version
                                else assertEquals(checkpoint, update.version)
                            }
                            is InitialValuesUpdate -> {
                                assertEquals(checkpoint, update.version)
                                assertEquals(emptyList(), cache)
                                resets++
                            }
                            else -> Unit
                        }
                        if (headers == 1 && update is AdditionUpdate && update.key == keys[2]) {
                            assertEquals(listOf(keys[0], keys[2]), cache.map { it.key })
                        }
                        val finished = if (finalKey == null) update is InitialValuesUpdate
                            else update is AdditionUpdate && update.key == keys[finalKey]
                        !(headers == 2 && finished)
                    }.collect()
                }
                assertEquals(source.execute(scan).values, cache)
                assertEquals(2, headers)
                assertEquals(1, resets)
                assertEquals(2, openings.get())
            } finally {
                remote.close()
            }
        } finally {
            server.stop(0, 1_000)
            source.close()
        }
    }

    @Test
    fun subscriptionGapReachesTheClientAndRequiresAnExplicitReopen() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val setups = AtomicInteger()
        val openingReceived = CompletableDeferred<Unit>()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> {
                val updates = source.executeFlow(request)
                if (setups.incrementAndGet() > 1) return updates
                return flow {
                    emit(updates.first())
                    openingReceived.await()
                    throw UpdateStreamGapException()
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            remoteStoreModule(served)
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(
                "http://127.0.0.1:$port",
                flowRetryPolicy = RemoteFlowRetryPolicy.Default,
            ))
            try {
                var openingFrames = 0
                val request = SimpleMarykModel.scan(allowTableScan = true)
                assertFailsWith<UpdateStreamGapException> {
                    withTimeout(5_000) {
                        remote.executeFlow(request).collect {
                            openingFrames++
                            openingReceived.complete(Unit)
                        }
                    }
                }
                assertEquals(1, openingFrames)
                assertEquals(1, setups.get())
                withTimeout(5_000) { remote.executeFlow(request).first() }
                assertEquals(2, setups.get())
            } finally {
                remote.close()
            }
        } finally {
            server.stop(0, 1_000)
            source.close()
        }
    }

    @Test
    fun serverListenerOverflowReportsGapInsteadOfRetrying() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val setups = AtomicInteger()
        val resumeServer = CompletableDeferred<Unit>()
        val overflowObserved = CompletableDeferred<Unit>()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> {
                val updates = source.executeFlow(request)
                if (setups.incrementAndGet() > 1) return updates
                return flow {
                    updates.onCompletion { cause ->
                        if (cause is UpdateListenerOverflowException) overflowObserved.complete(Unit)
                    }.collect { update ->
                        emit(update)
                        if (update is InitialValuesUpdate) resumeServer.await()
                    }
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            remoteStoreModule(served)
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            val remote = RemoteDataStore.connect(RemoteStoreConfig(
                "http://127.0.0.1:$port",
                flowRetryPolicy = RemoteFlowRetryPolicy.Default,
            ))
            try {
                val records = Array(256) { index ->
                    val key = SimpleMarykModel.key(ByteArray(16).apply { this[0] = index.toByte() })
                    key to SimpleMarykModel.create { value with "ha row $index" }
                }
                val request = SimpleMarykModel.scan(limit = records.size.toUInt(), allowTableScan = true)
                var openingFrames = 0
                val termination = runCatching {
                    withTimeout(5_000) {
                        coroutineScope {
                            val probeReady = CompletableDeferred<Unit>()
                            val probe = async {
                                source.executeFlow(SimpleMarykModel.get(records.last().first))
                                    .onEach { if (it is InitialValuesUpdate) probeReady.complete(Unit) }
                                    .first { it is AdditionUpdate }
                            }
                            probeReady.await()
                            remote.executeFlow(request).collect { update ->
                                if (update is InitialValuesUpdate && ++openingFrames == 1) {
                                    val statuses = source.execute(SimpleMarykModel.add(*records)).statuses
                                    assertEquals(records.size, statuses.filterIsInstance<AddSuccess<*>>().size)
                                    // The healthy listener's last row confirms dispatch crossed the stalled mailbox.
                                    probe.await()
                                    resumeServer.complete(Unit)
                                }
                            }
                        }
                    }
                }.exceptionOrNull()
                assertTrue(overflowObserved.isCompleted, "The live datastore listener should have overflowed")
                assertIs<UpdateStreamGapException>(termination)
                assertEquals(1, openingFrames)
                assertEquals(1, setups.get())
                val fresh = withTimeout(5_000) { remote.executeFlow(request).first() }
                assertEquals(source.execute(request).values, assertIs<InitialValuesUpdate<SimpleMarykModel>>(fresh).values)
                assertEquals(2, setups.get())
            } finally {
                resumeServer.complete(Unit)
                remote.close()
            }
        } finally {
            server.stop(0, 1_000)
            source.close()
        }
    }

    @Test
    fun abruptDisconnectCancelsIdleBackupAndReleasesAdmission() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val served = object : IsDataStore by source, StateBackupDataStore by source {
            override suspend fun writeStateBackup(
                writer: DataStoreStateBackupWriter,
                options: DataStoreStateBackupOptions,
            ): DataStoreStateBackupManifest {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    finished.complete(Unit)
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            remoteStoreModule(served, limits = RemoteStoreServerLimits(maxConcurrentCalls = 1))
        }.start(wait = false)
        val client = createDefaultHttpClient()
        var socket: Socket? = null
        try {
            val port = server.engine.resolvedConnectors().single().port
            val schema = requireNotNull(client.get("http://127.0.0.1:$port${RemoteStoreProtocol.infoPath}")
                .headers[RemoteStoreProtocol.stateSchemaHeader])
            socket = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port).also {
                    it.getOutputStream().write((
                        "GET ${RemoteStoreProtocol.stateBackupPath}?captureId=${Uuid.random()} HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "${RemoteStoreProtocol.stateSchemaHeader}: $schema\r\n" +
                            "${RemoteStoreProtocol.valueStorageFormatHeader}: ${StorageFormat.CURRENT}\r\n\r\n"
                        ).encodeToByteArray())
                    it.getOutputStream().flush()
                }
            }
            withTimeout(5_000) { entered.await() }
            assertEquals(HttpStatusCode.ServiceUnavailable, client.get("http://127.0.0.1:$port/v1/info").status)
            socket.setSoLinger(true, 0)
            socket.close()
            withTimeout(2_000) { finished.await() }
            // Reacquisition also checks that cleanup releases the deferred call permit.
            withTimeout(5_000) {
                while (client.get("http://127.0.0.1:$port/v1/info").status == HttpStatusCode.ServiceUnavailable) {
                    yield()
                }
            }
        } finally {
            socket?.close()
            client.close()
            server.stop(0, 1_000)
            source.close()
        }
    }

    @Test
    fun disconnectDuringSubscriptionSetupReleasesCallAndFlowPermits() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val setups = AtomicInteger()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ,
            ): Flow<IsUpdateResponse<DM>> {
                if (setups.incrementAndGet() > 1) return source.executeFlow(request)
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    finished.complete(Unit)
                }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            remoteStoreModule(served, limits = RemoteStoreServerLimits(maxConcurrentCalls = 1, maxConcurrentFlows = 1))
        }.start(wait = false)
        val client = createDefaultHttpClient()
        var socket: Socket? = null
        try {
            val port = server.engine.resolvedConnectors().single().port
            val context = RequestContext(DefinitionsContext(dataModels = mutableMapOf(
                SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel),
            )))
            val payload = RemoteStoreCodec.encode(
                Requests.Serializer,
                Requests(SimpleMarykModel.scan(allowTableScan = true)),
                context,
            )
            socket = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port).also {
                    it.getOutputStream().apply {
                        write(("POST ${RemoteStoreProtocol.flowPath} HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "Content-Type: ${RemoteStoreProtocol.contentType}\r\n" +
                            "Content-Length: ${payload.size}\r\n" +
                            "${RemoteStoreProtocol.valueStorageFormatHeader}: ${StorageFormat.CURRENT}\r\n\r\n").encodeToByteArray())
                        write(payload)
                        flush()
                    }
                }
            }
            withTimeout(5_000) { entered.await() }
            socket.setSoLinger(true, 0)
            socket.close()
            withTimeout(2_000) { finished.await() }
            withTimeout(5_000) {
                while (client.get("http://127.0.0.1:$port/v1/info").status == HttpStatusCode.ServiceUnavailable) yield()
            }
            // A second subscription reaches setup only if both permits were returned.
            val remote = RemoteDataStore.connect(RemoteStoreConfig("http://127.0.0.1:$port"))
            try {
                withTimeout(5_000) { remote.executeFlow(SimpleMarykModel.scan(allowTableScan = true)).first() }
                assertEquals(2, setups.get())
            } finally { remote.close() }
        } finally {
            socket?.close()
            client.close()
            server.stop(0, 1_000)
            source.close()
        }
    }

    @Test
    fun disconnectDoesNotCancelAnAcceptedMutation() = runBoundedIntegrationTest<Unit> {
        val source = InMemoryDataStore.open(dataModelsById = mapOf(1u to SimpleMarykModel))
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val served = object : IsDataStore by source {
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                try {
                    entered.complete(Unit)
                    proceed.await()
                    return source.execute(request)
                } finally { finished.complete(Unit) }
            }
        }
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { remoteStoreModule(served) }.start(false)
        var socket: Socket? = null
        try {
            val port = server.engine.resolvedConnectors().single().port
            val context = RequestContext(DefinitionsContext(dataModels = mutableMapOf(
                SimpleMarykModel.Meta.name to DataModelReference(SimpleMarykModel),
            )))
            val payload = RemoteStoreCodec.encode(Requests.Serializer,
                Requests(SimpleMarykModel.add(SimpleMarykModel.create { value with "ha committed after disconnect" })), context)
            socket = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port).also {
                    it.getOutputStream().apply {
                        write(("POST ${RemoteStoreProtocol.executePath} HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:$port\r\n" +
                            "Content-Type: ${RemoteStoreProtocol.contentType}\r\n" +
                            "Content-Length: ${payload.size}\r\n" +
                            "${RemoteStoreProtocol.valueStorageFormatHeader}: ${StorageFormat.CURRENT}\r\n\r\n").encodeToByteArray())
                        write(payload)
                        flush()
                    }
                }
            }
            withTimeout(5_000) { entered.await() }
            socket.setSoLinger(true, 0)
            socket.close()
            assertNull(withTimeoutOrNull(200) { finished.await() }, "Disconnect must not cancel accepted mutations")
            proceed.complete(Unit)
            withTimeout(5_000) { finished.await() }
            val rows: ValuesResponse<SimpleMarykModel> = source.execute(SimpleMarykModel.scan(allowTableScan = true))
            assertEquals("ha committed after disconnect", rows.values.single().values { value })
        } finally {
            proceed.complete(Unit)
            socket?.close()
            server.stop(0, 1_000)
            source.close()
        }
    }

}
