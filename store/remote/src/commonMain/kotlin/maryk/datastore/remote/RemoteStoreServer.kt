package maryk.datastore.remote


import kotlin.time.TimeSource
import kotlin.uuid.Uuid

import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.MAX_SCAN_BOUNDARY_BYTES
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.scanPages
import maryk.datastore.shared.ScanPageStore
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.supportsStateBackup

import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.changeRequestTypes
import maryk.datastore.shared.RestoreVersionTransportCodec
import maryk.datastore.shared.RestoreTargetKeysTransportCodec
import maryk.datastore.shared.RestoreTargetCreationVerifier
import maryk.datastore.shared.RestoreTargetCreationTransportCodec
import maryk.core.properties.types.Key
import maryk.datastore.shared.HistoryBackupAllocationSource
import maryk.datastore.shared.HistoryBackupCoverage
import maryk.core.exceptions.StorageException
import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.bucket.DateHistogram
import maryk.core.aggregations.bucket.EnumValues
import maryk.core.aggregations.bucket.Types
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.request.path
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.io.readByteArray
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.RequestAdmissionException
import maryk.core.models.IsObjectDataModel
import maryk.core.models.migration.StorageFormat
import maryk.core.models.migration.hasLegacyTransportStorage
import maryk.core.models.IsRootDataModel
import maryk.core.models.asValues
import maryk.core.models.serializers.IsObjectDataModelSerializer
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.index.Normalize
import maryk.core.properties.definitions.index.Reversed
import maryk.core.properties.definitions.index.Split
import maryk.core.properties.definitions.index.namedSearchIndex
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsIndexablePropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.ObjectReferencePropertyReference
import maryk.core.query.DefinitionsContext
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.RequestContext
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.filters.Exists
import maryk.core.query.filters.GeoWithinBox
import maryk.core.query.filters.GeoWithinPolygon
import maryk.core.query.filters.GeoWithinRadius
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.IsFilterList
import maryk.core.query.filters.IsReferenceAnyPairsFilter
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.RegEx
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.filters.ValueIn
import maryk.core.query.requests.CollectRequest
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.TransactionReceiptDataStore
import maryk.datastore.shared.executeTransaction
import maryk.datastore.shared.transactionReceiptUnavailable
import maryk.datastore.shared.transactionCapabilities
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AtomicStatus
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.atomicCapabilities
import maryk.datastore.shared.supportsAtomicRequests
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.IsTransportableRequest
import maryk.core.query.requests.Requests
import maryk.core.query.requests.RequestType
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsDataModelResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.statuses.AuthFail
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.core.properties.types.TypedValue
import maryk.core.values.ObjectValues
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.retainsHardDeletedHistory
import maryk.datastore.shared.DataStoreReadBudgetExceeded
import maryk.datastore.shared.supportsSnapshotVersion
import maryk.datastore.shared.captureSnapshotVersion
import maryk.datastore.shared.migration.MigrationAdmin
import maryk.datastore.shared.requireSafeUpdateVersion
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.updates.UpdateListenerOverflowException
import maryk.datastore.shared.updates.UpdateStreamGapException

class RemoteStoreServer(
    private val dataStore: IsDataStore,
) {
    fun start(
        host: String,
        port: Int,
        wait: Boolean = true,
        config: RemoteStoreServerConfig = RemoteStoreServerConfig(),
    ): RemoteStoreServerHandle = start(host, port, wait, config, RemoteStoreServerLimits())

    fun start(
        host: String,
        port: Int,
        wait: Boolean,
        config: RemoteStoreServerConfig,
        limits: RemoteStoreServerLimits,
    ): RemoteStoreServerHandle {
        validateRemoteStoreServerBinding(host, config, limits)
        val rootConfig = serverConfig {
            parentCoroutineContext = CoroutineExceptionHandler { _, error ->
                environment.log.error("Remote store server failed", error)
            }
            module {
                remoteStoreModule(dataStore, config, limits)
            }
        }
        val engine = embeddedServer(CIO, rootConfig) {
            connectors.add(EngineConnectorBuilder().apply {
                this.host = host
                this.port = port
            })
            connectionIdleTimeoutSeconds = limits.connectionIdleTimeoutSeconds
        }
        try {
            engine.start(wait = wait)
        } catch (error: Throwable) {
            // CIO can cancel its server job before the bind error reaches its startup waiter.
            var cause = error
            while (cause is CancellationException) {
                val underlying = cause.cause ?: break
                if (underlying === cause) break
                cause = underlying
            }
            val failure = if (cause is Exception && cause !is CancellationException) cause else error
            runCatching { engine.stop(0, 0) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        return KtorRemoteStoreServerHandle(engine)
    }
}

interface RemoteStoreServerHandle {
    fun stop(gracePeriodMillis: Long = 0, timeoutMillis: Long = 0)
}

/** Await the port bound by the listener returned from [RemoteStoreServer.start]. */
suspend fun RemoteStoreServerHandle.awaitBoundPort(): Int =
    (this as? KtorRemoteStoreServerHandle)?.awaitBoundPort()
        ?: throw UnsupportedOperationException("This remote store server handle cannot report its port")

private class KtorRemoteStoreServerHandle(
    private val engine: EmbeddedServer<*, *>,
) : RemoteStoreServerHandle {
    suspend fun awaitBoundPort(): Int = engine.engine.resolvedConnectors().single().port

    override fun stop(gracePeriodMillis: Long, timeoutMillis: Long) {
        engine.stop(gracePeriodMillis, timeoutMillis)
    }
}

fun validateRemoteStoreServerBinding(host: String, config: RemoteStoreServerConfig) {
    validateRemoteStoreServerBinding(host, config, RemoteStoreServerLimits())
}

fun validateRemoteStoreServerBinding(
    host: String,
    config: RemoteStoreServerConfig,
    limits: RemoteStoreServerLimits,
) {
    if (host.isBlank()) {
        throw IllegalArgumentException("Remote Store host cannot be blank")
    }
    if (config.bearerToken != null && config.bearerToken.isBlank()) {
        throw IllegalArgumentException("Remote Store bearer token cannot be blank")
    }
    require(config.flowHeartbeatMillis == null || config.flowHeartbeatMillis > 0) {
        "Remote Store flow heartbeat interval must be positive"
    }
    require(limits.maxConcurrentCalls >= 0) {
        "Remote Store max concurrent calls cannot be negative"
    }
    require(limits.maxConcurrentFlows >= 0) {
        "Remote Store max concurrent flows cannot be negative"
    }
    require(limits.requestBodyReadTimeoutMillis > 0) {
        "Remote Store request body read timeout must be positive"
    }
    require(limits.connectionIdleTimeoutSeconds > 0) {
        "Remote Store connection idle timeout must be positive"
    }
    if (!host.isLoopbackRemoteHost() && !config.allowInsecureRemoteBinding) {
        throw IllegalArgumentException(
            "Remote Store refuses a non-loopback plaintext bind; use a loopback bind behind TLS or SSH, " +
                "or explicitly allow insecure remote binding"
        )
    }
}

internal fun Application.remoteStoreModule(
    dataStore: IsDataStore,
    config: RemoteStoreServerConfig = RemoteStoreServerConfig(),
    limits: RemoteStoreServerLimits = RemoteStoreServerLimits(),
) {
    if (config.bearerToken != null && config.bearerToken.isBlank()) {
        throw IllegalArgumentException("Remote Store bearer token cannot be blank")
    }
    require(config.flowHeartbeatMillis == null || config.flowHeartbeatMillis > 0) {
        "Remote Store flow heartbeat interval must be positive"
    }
    require(limits.maxConcurrentCalls >= 0) {
        "Remote Store max concurrent calls cannot be negative"
    }
    require(limits.maxConcurrentFlows >= 0) {
        "Remote Store max concurrent flows cannot be negative"
    }
    require(limits.requestBodyReadTimeoutMillis > 0) {
        "Remote Store request body read timeout must be positive"
    }
    require(limits.connectionIdleTimeoutSeconds > 0) {
        "Remote Store connection idle timeout must be positive"
    }
    val callAdmission = RequestAdmission(limits.maxConcurrentCalls)
    val cancellationAdmission = RequestAdmission(limits.maxConcurrentCalls)
    val stateCaptures = RemoteStateCaptureRegistry(limits.maxConcurrentCalls)
    val flowAdmission = RequestAdmission(limits.maxConcurrentFlows)
    val info = buildRemoteStoreInfo(dataStore)
    // 0.15 clients compare the whole info payload byte for byte before recovering
    // a receipt. Even unknown, optional protobuf fields change that comparison.
    val legacyInfo = info.copy(supportsMapValueGraphs = false, supportsScanPages = false)
    // Definitions are fixed for the lifetime of this route registration.
    val receiptOrigin = Uuid.random()
    val stateSchema = receiptOrigin.toString()
    val receiptStore = dataStore as? TransactionReceiptDataStore
    val receiptStoreId = receiptStore?.transactionReceiptStoreId

    fun requireSchemaBinding(call: ApplicationCall) {
        if (call.request.headers[RemoteStoreProtocol.stateSchemaHeader] != stateSchema) {
            throw RequestValidationException(HttpStatusCode.Conflict, "Remote schema binding is missing or stale; reconnect to refresh definitions")
        }
    }

    fun requireTypedRequest(call: ApplicationCall, requireBinding: Boolean = false) {
        if (requireBinding || requestMediaType(call) == RemoteStoreProtocol.schemaBoundRequestContentType ||
            call.request.headers[RemoteStoreProtocol.stateSchemaHeader] != null
        ) {
            requireRequestContentType(call, RemoteStoreProtocol.schemaBoundRequestContentType)
            requireSchemaBinding(call)
            call.response.header(RemoteStoreProtocol.stateSchemaHeader, stateSchema)
        } else {
            requireRequestContentType(call, RemoteStoreProtocol.contentType)
        }
    }

    fun checkOptionalSchemaBinding(call: ApplicationCall) {
        if (call.request.headers[RemoteStoreProtocol.stateSchemaHeader] != null) {
            requireSchemaBinding(call)
            call.response.header(RemoteStoreProtocol.stateSchemaHeader, stateSchema)
        }
    }

    routing {
        intercept(ApplicationCallPipeline.Call) {
            if (info.valueStorageFormat == StorageFormat.CURRENT.toUInt() && context.request.path() != RemoteStoreProtocol.infoPath &&
                context.request.headers[RemoteStoreProtocol.valueStorageFormatHeader] != StorageFormat.CURRENT.toString()) {
                context.respondText("Value transport format differs; upgrade the client and server together", status = HttpStatusCode.BadRequest)
                finish()
                return@intercept
            }
            val admission = if (context.request.path() == RemoteStoreProtocol.stateBackupCancelPath) cancellationAdmission else callAdmission
            val callPermit = admission.tryAcquire()
            if (callPermit == null) {
                context.respondText("Remote Store is at call capacity", status = HttpStatusCode.ServiceUnavailable)
                finish()
                return@intercept
            }
            context.attributes.put(RemoteStoreCallAdmissionPermitKey, callPermit)
            try {
                proceed()
            } finally {
                callPermit.releaseUnlessDeferred()
            }
        }

        get(RemoteStoreProtocol.infoPath) {
            val principal = call.authenticate(config) ?: return@get
            if (!call.authorize(config, principal, RemoteStoreOperation.Info)) return@get
            call.respondValidationErrors {
                val version = call.request.headers[RemoteStoreProtocol.infoVersionHeader]
                val bytes = RemoteStoreCodec.encode(
                    RemoteStoreInfo.Serializer,
                    if (version == RemoteStoreProtocol.readCapabilitiesInfoVersion) info else legacyInfo,
                    DefinitionsConversionContext(),
                    MAX_FRAME_SIZE_BYTES,
                )
                call.response.headers.append(HttpHeaders.Vary, RemoteStoreProtocol.infoVersionHeader)
                call.response.header(RemoteStoreProtocol.scanRowsHeader, "1")
                call.response.headers.append(RemoteStoreProtocol.stateSchemaHeader, stateSchema)
                receiptStoreId?.let { call.response.headers.append(RemoteStoreProtocol.transactionReceiptStoreHeader, it) }
                call.respondBytes(bytes, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }

        get(RemoteStoreProtocol.snapshotVersionPath) {
            val principal = call.authenticate(config) ?: return@get
            if (
                !call.authorize(
                    config,
                    principal,
                    RemoteStoreOperation.SnapshotVersion,
                )
            ) return@get
            call.respondValidationErrors {
                checkOptionalSchemaBinding(call)
                call.respondBytes(
                    RemoteStoreCodec.encodeVersion(dataStore.captureSnapshotVersion()),
                    ContentType.parse(RemoteStoreProtocol.contentType),
                )
            }
        }

        get(RemoteStoreProtocol.historyAllocationsPath) {
            val principal = call.authenticate(config) ?: return@get
            call.respondValidationErrors {
                checkOptionalSchemaBinding(call)
                val source = (dataStore as? HistoryBackupAllocationSource)?.takeIf { it.supportsHistoryAllocations && dataStore.keepAllVersions }
                    ?: throw RequestValidationException(HttpStatusCode.NotImplemented, "History allocation export is unsupported")
                val parameters = call.request.queryParameters
                val modelName = parameters["model"] ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Missing model")
                if (!call.authorize(config, principal, RemoteStoreOperation.Execute, RequestType.GetChanges, modelName)) return@respondValidationErrors
                val modelId = dataStore.dataModelIdsByString[modelName]
                val model = modelId?.let { dataStore.dataModelsById[it] }
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Unknown history allocation model")
                val key = decodeRequest("history allocation key") {
                    val encoded = requireNotNull(parameters["key"]) { "Missing record key" }
                    Key<IsRootDataModel>(encoded).also { require(it.size == model.Meta.keyByteSize) { "Invalid record key size" } }
                }
                val creation = parameters["creationVersion"]?.toULongOrNull()
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Invalid creation version")
                val cutoff = parameters["toVersion"]?.toULongOrNull()
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Invalid history cutoff")
                val maxVersions = parameters["maxVersions"]?.toUIntOrNull()?.takeIf { it > 0u }
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Invalid history revision limit")
                if (creation > cutoff || cutoff >= ULong.MAX_VALUE - 1uL) {
                    throw RequestValidationException(HttpStatusCode.BadRequest, "Invalid history allocation boundaries")
                }
                val result = RemoteHistoryAllocations(source.readHistoryAllocations(model, key, creation, cutoff, maxVersions))
                val bytes = RemoteStoreCodec.encode(RemoteHistoryAllocations.Serializer, result, null, MAX_FRAME_SIZE_BYTES)
                call.respondBytes(bytes, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }.apply {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        get(RemoteStoreProtocol.historyBackupCoveragePath) {
            val principal = call.authenticate(config) ?: return@get
            call.respondValidationErrors {
                checkOptionalSchemaBinding(call)
                val parameters = call.request.queryParameters
                val modelName = parameters["model"] ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Missing model")
                if (!call.authorize(config, principal, RemoteStoreOperation.Execute, RequestType.Scan, modelName) ||
                    !call.authorize(config, principal, RemoteStoreOperation.Execute, RequestType.GetChanges, modelName)
                ) return@respondValidationErrors
                val source = (dataStore as? HistoryBackupCoverage)?.takeIf { info.supportsHistoryBackupCoverage }
                    ?: throw RequestValidationException(HttpStatusCode.NotImplemented, "History backup coverage is unsupported")
                val model = dataStore.dataModelIdsByString[modelName]?.let(dataStore.dataModelsById::get)
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Unknown history backup model")
                val cutoff = parameters["toVersion"]?.toULongOrNull()
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Invalid history cutoff")
                try {
                    source.verifyHistoryBackupCoverage(model, cutoff)
                } catch (_: StorageException) {
                    throw RequestValidationException(HttpStatusCode.Conflict, "History backup coverage check found inconsistent primary data")
                }
                call.respondBytes(RemoteStoreCodec.encodeVersion(cutoff), ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }.apply {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        get(RemoteStoreProtocol.retainedDeletedLifetimesPath) {
            val principal = call.authenticate(config) ?: return@get
            call.respondValidationErrors {
                requireSchemaBinding(call)
                val modelName = call.request.queryParameters["model"]
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Missing model")
                if (!call.authorize(config, principal, RemoteStoreOperation.Execute, RequestType.Scan, modelName) ||
                    !call.authorize(config, principal, RemoteStoreOperation.Execute, RequestType.GetChanges, modelName)
                ) return@respondValidationErrors
                val source = dataStore.retainedDeletedHistorySource?.takeIf { info.supportsRetainedDeletedLifetimes == true }
                    ?: throw RequestValidationException(HttpStatusCode.NotImplemented, "Retained deletion history is unsupported")
                val model = dataStore.dataModelIdsByString[modelName]?.let(dataStore.dataModelsById::get)
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Unknown retained history model")
                val offset = call.request.queryParameters["offset"]?.let {
                    it.toIntOrNull()?.takeIf { value -> value >= 0 }
                        ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Invalid retained history offset")
                } ?: 0
                val lifetimes = RemoteRetainedDeletedLifetimes(source.retainedDeletedLifetimes(model, offset).map {
                    RemoteRetainedDeletedLifetime(it.key, it.createdAt, it.deletedAt)
                })
                val bytes = RemoteStoreCodec.encode(RemoteRetainedDeletedLifetimes.Serializer, lifetimes, null, MAX_FRAME_SIZE_BYTES)
                call.response.headers.append(RemoteStoreProtocol.stateSchemaHeader, stateSchema)
                call.respondBytes(bytes, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }.apply {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        fun Route.postExecute(path: String, receiptOnly: Boolean) = post(path) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                requireTypedRequest(call, requireBinding = receiptOnly)
                val requestBytes = readRequestBytes(call, "execute", limits)
                val requestContext = createRequestContext(dataStore).also {
                    it.rejectUnknownProtoBufFields = call.request.headers[RemoteStoreProtocol.stateSchemaHeader] != null
                }
                val requests = decodeRequest(
                    operation = "execute",
                    decode = { RemoteStoreCodec.decodeValues(Requests.Serializer, requestBytes, requestContext) },
                )

                @Suppress("UNCHECKED_CAST")
                val rawTypedRequests = (
                    requests.original(Requests.requests.index) as? List<TypedValue<RequestType, Any>>
                ).orEmpty()
                if (receiptOnly && rawTypedRequests.singleOrNull()?.type != RequestType.Transaction) {
                    throw RequestValidationException(HttpStatusCode.BadRequest, "A receipt lookup requires a single commit request")
                }
                val rawRequests = rawTypedRequests.map { it.value }
                if (rawRequests.isEmpty()) {
                    throw RequestValidationException(HttpStatusCode.BadRequest, "Remote execute request list cannot be empty")
                }
                if (rawRequests.size > MAX_EXECUTE_REQUESTS) {
                    throw RequestValidationException(
                        HttpStatusCode.PayloadTooLarge,
                        "Remote execute request count exceeds max size: ${rawRequests.size} > $MAX_EXECUTE_REQUESTS",
                    )
                }
                val useBatchProtocol =
                    call.request.headers[RemoteStoreProtocol.executeProtocolHeader] ==
                        RemoteStoreProtocol.batchExecuteProtocol ||
                        rawRequests.size > 1
                val singleResponse = rawRequests.size == 1
                val framedSingleResponse = useBatchProtocol && singleResponse
                val scanCapture = call.request.headers[RemoteStoreProtocol.scanPageHeader]?.let { header ->
                    val limit = header.toIntOrNull()
                    if (!framedSingleResponse || rawTypedRequests.single().type != RequestType.Scan ||
                        limit == null || limit !in 1..MAX_SCAN_BOUNDARY_BYTES || dataStore !is ScanPageStore
                    ) throw RequestValidationException(HttpStatusCode.BadRequest, "Expected a supported bounded scan page")
                    ScanPageCapture(limit)
                }
                val contentType = ContentType.parse(RemoteStoreProtocol.contentType)
                val allowSharedOrderedView = call.request.headers[RemoteStoreProtocol.orderedViewHeader] ==
                    RemoteStoreProtocol.sharedOrderedViewVersion
                val preparedRequests = rawRequests.map { rawRequest ->
                    try {
                        call.prepareExecuteRequest(
                            rawRequest = rawRequest,
                            config = config,
                            principal = principal,
                        )
                    } catch (error: RequestValidationException) {
                        if (!error.mayNeedCollectedResult) throw error
                        null
                    }
                }
                if (preparedRequests.any { it == null }) {
                    val mayMutate = preparedRequests.any { it?.executableRequest?.requestType.isMutationRequestType() } ||
                        rawTypedRequests.indices.any { index ->
                            preparedRequests[index] == null &&
                                rawTypedRequests[index].type.isMutationOrCollectRequestType()
                        }
                    if (mayMutate) {
                        throw RequestValidationException(
                            HttpStatusCode.BadRequest,
                            "Remote mutation batch cannot depend on an unresolved collected result",
                        )
                    }
                }
                if (rawRequests.size > 1 && preparedRequests.any { it?.authorized == false }) {
                    throw RequestValidationException(
                        HttpStatusCode.Forbidden,
                        "Remote execute batch is not authorized",
                    )
                }
                val responseChunks = ArrayList<ByteArray>(if (singleResponse) 0 else rawRequests.size * 2)
                var totalSize = 0
                for ((index, rawRequest) in rawRequests.withIndex()) {
                    val preparedRequest = preparedRequests[index] ?: try {
                        call.prepareExecuteRequest(rawRequest, config, principal)
                    } catch (error: RequestValidationException) {
                        if (index == 0) throw error
                        throw PartialBatchRequestException(index, error)
                    }
                    val request = preparedRequest.request
                    val executableRequest = preparedRequest.executableRequest
                    val receiptRequest = if (receiptOnly) {
                        (request as? TransactionRequest)?.takeIf { it.commit }
                            ?: throw RequestValidationException(HttpStatusCode.BadRequest, "A receipt lookup requires a commit request")
                    } else null
                    val original = preparedRequest.storeRequest
                    val storeRequest = if (original is ScanRequest<*> && call.request.headers[RemoteStoreProtocol.bytePagesHeader] == "1") {
                        original.withByteLimitedPages()
                    } else original
                    val rawResponse = if (preparedRequest.authorized) {
                        try {
                            if (scanCapture != null) {
                                val scan = storeRequest as? ScanRequest<*>
                                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Expected a value scan")
                                (dataStore as ScanPageStore).executeScanPage(scan, scanCapture)
                            } else if (receiptRequest != null) {
                                val origin = call.request.headers[RemoteStoreProtocol.transactionReceiptOriginHeader]
                                    ?.let(Uuid::parseOrNull)
                                if (origin != null && receiptStoreId != null &&
                                    call.request.headers[RemoteStoreProtocol.transactionReceiptStoreHeader] == receiptStoreId
                                ) requireNotNull(receiptStore).readTransactionReceipt(receiptRequest, origin)
                                else transactionReceiptUnavailable()
                            } else if (executableRequest is TransactionRequest) {
                                if (executableRequest.commit && receiptStoreId != null &&
                                    call.request.headers[RemoteStoreProtocol.stateSchemaHeader] != null
                                ) requireNotNull(receiptStore).executeTransactionWithReceiptOrigin(executableRequest, receiptOrigin)
                                else dataStore.executeTransaction(executableRequest)
                            } else if (executableRequest is AtomicRequest) dataStore.executeAtomic(executableRequest)
                            else dataStore.execute(requireNotNull(storeRequest))
                        } catch (error: RequestException) {
                            if (index == 0) throw error
                            throw PartialBatchRequestException(index, error)
                        }
                    } else {
                        if (executableRequest is TransactionRequest) TransactionResponse(if (executableRequest.commit) TransactionStatus.OutcomeUnknown else TransactionStatus.Aborted, message = "Transaction is not authorized")
                        else if (executableRequest is AtomicRequest) AtomicResponse(AtomicStatus.Rejected, message = "Atomic operation is not authorized")
                        else authorizationFailure(requireNotNull(original))
                            ?: throw RequestValidationException(
                                HttpStatusCode.Forbidden,
                                "Remote execute operation is not authorized"
                            )
                    }
                    val response = redactMutationResponse(rawResponse, config.authorizer, principal)
                    if (request is CollectRequest<*, *>) {
                        requestContext.addToCollect(request.name, request.request)
                        @Suppress("UNCHECKED_CAST")
                        val responseModel = request.responseModel as IsObjectDataModel<IsResponse>
                        requestContext.collectResult(
                            request.name,
                            responseModel.asValues(response, requestContext),
                        )
                    }
                    val dataModel = storeRequest?.dataModel
                    val responseContext = RequestContext(requestContext.definitionsContext, dataModel = dataModel).also {
                        it.allowSharedOrderedView = allowSharedOrderedView
                    }
                    @Suppress("UNCHECKED_CAST")
                    val responseBytes = try {
                        RemoteStoreCodec.encode(
                            executableRequest.responseModel.Serializer as IsObjectDataModelSerializer<Any, *, RequestContext, RequestContext>,
                            response as Any,
                            responseContext,
                            MAX_FRAME_SIZE_BYTES,
                            framed = framedSingleResponse,
                        )
                    } catch (error: Throwable) {
                        error.rethrowIfFatal()
                        if (executableRequest.requestType.isMutationRequestType()) {
                            throw MutationOutcomeUnknownException(error)
                        }
                        if (index > 0) {
                            throw PartialBatchRequestException(index, error)
                        }
                        if (executableRequest.requestType == RequestType.GetChanges && error is RemotePayloadLimitExceeded) {
                            throw OversizedHistoryResponse(requireNotNull(error.message))
                        }
                        throw error
                    }
                    val payloadSize = responseBytes.size - if (framedSingleResponse) Int.SIZE_BYTES else 0
                    if (payloadSize == 0) {
                        throw IllegalStateException("Remote execute response cannot be empty")
                    }
                    if (payloadSize > MAX_FRAME_SIZE_BYTES) {
                        throw IllegalStateException(
                            "Remote execute response frame exceeds max size: $payloadSize > $MAX_FRAME_SIZE_BYTES"
                        )
                    }
                    if (scanCapture != null) {
                        val page = scanCapture.appendTo(responseBytes, response as ValuesResponse<*>)
                        call.response.header(RemoteStoreProtocol.scanPageHeader, "1")
                        call.respondBytes(page, contentType)
                        return@respondValidationErrors
                    }
                    if (singleResponse && (!useBatchProtocol || responseBytes.size <= RemoteStoreProtocol.smallBatchResponseBytes)) {
                        call.respondBytes(responseBytes, contentType)
                        return@respondValidationErrors
                    }
                    if (framedSingleResponse) {
                        responseChunks.add(responseBytes)
                        totalSize = responseBytes.size
                        break
                    }
                    val lengthPrefix = RemoteStoreCodec.lengthPrefix(responseBytes.size)
                    val chunkSize = lengthPrefix.size + responseBytes.size
                    if (totalSize > MAX_BATCH_RESPONSE_BODY_BYTES - chunkSize) {
                        if (index > 0) {
                            throw PartialBatchRequestException(
                                index + 1,
                                RequestValidationException(
                                    HttpStatusCode.PayloadTooLarge,
                                    "Remote execute response exceeds max size: ${totalSize + chunkSize} > $MAX_BATCH_RESPONSE_BODY_BYTES",
                                ),
                            )
                        }
                        throw RequestValidationException(
                            HttpStatusCode.PayloadTooLarge,
                            "Remote execute response exceeds max size: ${totalSize + chunkSize} > $MAX_BATCH_RESPONSE_BODY_BYTES"
                        )
                    }
                    responseChunks.add(lengthPrefix)
                    responseChunks.add(responseBytes)
                    totalSize += chunkSize
                }
                if (totalSize <= RemoteStoreProtocol.smallBatchResponseBytes) {
                    // Tiny responses cost less as one bounded body than a writer coroutine.
                    val bytes = ByteArray(totalSize)
                    var offset = 0
                    for (chunk in responseChunks) {
                        chunk.copyInto(bytes, offset)
                        offset += chunk.size
                    }
                    responseChunks.clear()
                    call.respondBytes(bytes, contentType)
                } else {
                    // All requests and encodings have succeeded before starting the response.
                    // Write retained frames directly instead of allocating another full batch buffer.
                    val permit = call.attributes[RemoteStoreCallAdmissionPermitKey]
                    permit.deferRelease()
                    try {
                        call.respondBytesWriter(contentType, contentLength = totalSize.toLong()) {
                            try {
                                for (chunk in responseChunks) writeFully(chunk)
                            } finally {
                                responseChunks.clear()
                                permit.release()
                            }
                        }
                    } catch (error: Throwable) {
                        permit.release()
                        throw error
                    }
                }
            }
        }

        postExecute(RemoteStoreProtocol.executePath, receiptOnly = false)
        postExecute(RemoteStoreProtocol.transactionReceiptPath, receiptOnly = true)

        post(RemoteStoreProtocol.scanRowsPath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                requireTypedRequest(call, requireBinding = true)
                val bytes = readRequestBytes(call, "scan rows", limits)
                val context = createRequestContext(dataStore).also { it.rejectUnknownProtoBufFields = true }
                val requests = decodeRequest("scan rows") {
                    RemoteStoreCodec.decode(Requests.Serializer, bytes, context)
                }
                val rawRequests: List<Any> = requests.requests
                val scan = rawRequests.singleOrNull()?.let { resolveRequest(it, "scan rows") } as? ScanRequest<*>
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Expected one value scan")
                validateRequestWork(scan)
                suspend fun authorized(user: RemoteStorePrincipal) = call.authorizeRequestModels(
                    config, user, RemoteStoreOperation.Execute, scan, scan.dataModel.Meta.name,
                )
                if (!authorized(principal)) throw RequestValidationException(HttpStatusCode.Forbidden, "Scan denied")
                val permit = call.attributes[RemoteStoreCallAdmissionPermitKey]
                permit.deferRelease()
                try {
                    call.respondBytesWriter(ContentType.parse(RemoteStoreProtocol.streamContentType)) {
                        try {
                            // Each execute has released its reader before we suspend on network output.
                            dataStore.scanPages(scan.withByteLimitedPages()).collect { page ->
                                val user = call.resolvePrincipal(config)
                                if (user == null || !authorized(user)) throw RequestException("Scan authorization expired")
                                val responseContext = RequestContext(context.definitionsContext, dataModel = scan.dataModel)
                                writeFully(RemoteStoreCodec.encode(
                                    ValuesResponse.Serializer, page, responseContext, MAX_FRAME_SIZE_BYTES, framed = true,
                                ))
                                flush()
                            }
                        } finally {
                            permit.release()
                        }
                    }
                } catch (error: Throwable) {
                    permit.release()
                    throw error
                }
            }
        }.apply {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        post(RemoteStoreProtocol.flowPath) {
            val flowPermit = flowAdmission.tryAcquire()
            if (flowPermit == null) {
                call.respondText("Remote Store is at flow capacity", status = HttpStatusCode.ServiceUnavailable)
                return@post
            }
            try {
                val principal = call.authenticate(config) ?: return@post
                call.respondValidationErrors {
                    requireTypedRequest(call)
                val requestBytes = readRequestBytes(call, "flow", limits)
                    val requestContext = createRequestContext(dataStore).also {
                        it.rejectUnknownProtoBufFields = call.request.headers[RemoteStoreProtocol.stateSchemaHeader] != null
                    }
                val requests = decodeRequest(
                    operation = "flow",
                    decode = { RemoteStoreCodec.decode(Requests.Serializer, requestBytes, requestContext) },
                )
                @Suppress("UNCHECKED_CAST")
                val rawRequests = requests.requests as List<Any>
                val fetchRequest = rawRequests.singleOrNull()?.let { resolveRequest(it, operation = "flow") } as? IsFlowRequest<*, *>
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Remote flow expects a single flow request")
                validateRequestWork(fetchRequest)
                if (
                    !call.authorizeRequestModels(
                        config = config,
                        principal = principal,
                        operation = RemoteStoreOperation.Flow,
                        request = fetchRequest,
                        primaryModelName = fetchRequest.dataModel.Meta.name,
                        respondOnFailure = true,
                    )
                ) return@respondValidationErrors

                @Suppress("UNCHECKED_CAST")
                val typedFetch = fetchRequest as IsFlowRequest<IsRootDataModel, IsDataResponse<IsRootDataModel>>
                val supportsGapFrame = call.request.headers[RemoteStoreProtocol.flowGapHeader] ==
                    RemoteStoreProtocol.flowGapVersion
                val updates = try {
                    dataStore.executeFlow(typedFetch)
                } catch (failure: Exception) {
                    if (!supportsGapFrame || !failure.isSubscriptionGap()) throw failure
                    flow { throw failure }
                }
                val heartbeatMillis = config.flowHeartbeatMillis?.takeIf {
                    call.request.headers[RemoteStoreProtocol.flowProtocolHeader] ==
                        RemoteStoreProtocol.resumableFlowProtocol
                }
                suspend fun isStillAuthorized(): Boolean {
                    val renewedPrincipal = call.resolvePrincipal(config) ?: return false
                    return call.authorizeRequestModels(
                        config = config,
                        principal = renewedPrincipal,
                        operation = RemoteStoreOperation.Flow,
                        request = fetchRequest,
                        primaryModelName = fetchRequest.dataModel.Meta.name,
                        respondOnFailure = false,
                    )
                }

                val callPermit = call.attributes[RemoteStoreCallAdmissionPermitKey]
                if (supportsGapFrame) {
                    call.response.header(RemoteStoreProtocol.flowGapHeader, RemoteStoreProtocol.flowGapVersion)
                }
                flowPermit.deferRelease()
                callPermit.deferRelease()
                try {
                    call.respondBytesWriter(ContentType.parse(RemoteStoreProtocol.streamContentType)) {
                        supervisorScope {
                            val updateChannel = updates.buffer(capacity = 0).produceIn(this)
                            try {
                                while (true) {
                                    val updateResult = if (heartbeatMillis == null) {
                                        updateChannel.receiveCatching()
                                    } else {
                                        withTimeoutOrNull(heartbeatMillis) {
                                            updateChannel.receiveCatching()
                                        }
                                    }
                                    if (updateResult == null) {
                                        if (!isStillAuthorized()) break
                                        writeFully(RemoteStoreCodec.lengthPrefix(0))
                                        flush()
                                        continue
                                    }
                                    val failure = updateResult.exceptionOrNull()
                                    if (failure != null) {
                                        if (supportsGapFrame && failure.isSubscriptionGap()) {
                                            if (isStillAuthorized()) {
                                                writeFully(RemoteStoreProtocol.flowGapFrame)
                                                flush()
                                            }
                                            break
                                        }
                                        throw failure
                                    }
                                    val update = updateResult.getOrNull() ?: break
                                    if (!isStillAuthorized()) break
                                    val response = UpdatesResponse(fetchRequest.dataModel, listOf(update))
                                    val responseContext = RequestContext(requestContext.definitionsContext, dataModel = fetchRequest.dataModel)
                                    val responseBytes = RemoteStoreCodec.encode(UpdatesResponse.Serializer, response, responseContext, MAX_FRAME_SIZE_BYTES)
                                    writeFully(RemoteStoreCodec.lengthPrefix(responseBytes.size))
                                    writeFully(responseBytes)
                                    flush()
                                }
                            } finally {
                                updateChannel.cancel()
                                flowPermit.release()
                                callPermit.release()
                            }
                        }
                    }
                } catch (error: Throwable) {
                    flowPermit.release()
                    callPermit.release()
                    throw error
                }
                }
            } finally {
                flowPermit.releaseUnlessDeferred()
            }
        }.apply {
            // Only read streams opt in; accepted mutations may outlive their connection.
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        get(RemoteStoreProtocol.stateBackupPath) {
            val requestedAt = TimeSource.Monotonic.markNow()
            val principal = call.authenticate(config) ?: return@get
            call.respondValidationErrors {
                if (!dataStore.supportsStateBackup) throw RequestValidationException(HttpStatusCode.NotImplemented, "State backup is unsupported")
                requireSchemaBinding(call)
                val captureId = decodeRequest("state capture identity") { stateCaptureId(call) }
                val options = decodeRequest("state-backup options") {
                    val parameters = call.request.queryParameters
                    DataStoreStateBackupOptions(
                        batchSize = parameters["batchSize"]?.let { it.toUIntOrNull() ?: error("Invalid batchSize") } ?: 250u,
                        maxChunkBytes = parameters["maxChunkBytes"]?.let { it.toIntOrNull() ?: error("Invalid maxChunkBytes") } ?: 1_048_576,
                    )
                }
                suspend fun requireBackupAuthorization(modelName: String?) {
                    val currentPrincipal = call.resolvePrincipal(config)
                    if (currentPrincipal == null || !call.authorize(config, currentPrincipal, RemoteStoreOperation.StateBackup,
                            modelName = modelName, respondOnFailure = false)) {
                        throw RequestValidationException(HttpStatusCode.Forbidden, "Remote state backup is not authorized")
                    }
                }
                // Authorize the entire export before sending even the manifest or schema names.
                val names = dataStore.dataModelsById.values.map { it.Meta.name }
                if (names.isEmpty()) requireBackupAuthorization(null) else names.forEach { requireBackupAuthorization(it) }
                val permit = call.attributes[RemoteStoreCallAdmissionPermitKey]
                permit.deferRelease()
                try {
                    call.response.headers.append(RemoteStoreProtocol.stateSchemaHeader, stateSchema)
                    call.respondBytesWriter(ContentType.parse(RemoteStoreProtocol.stateStreamContentType)) {
                        try {
                            stateCaptures.capture(captureId, principal.id, requestedAt) {
                                writeStateBackupStream(dataStore, options, limits.connectionIdleTimeoutSeconds.toLong() * 1000,
                                    authorize = ::requireBackupAuthorization)
                            }
                        } finally { permit.release() }
                    }
                } catch (error: Throwable) { permit.release(); throw error }
            }
        }.apply {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        post(RemoteStoreProtocol.stateBackupCancelPath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                val id = decodeRequest("state capture identity") { stateCaptureId(call) }
                // This idempotent operation only cancels captures owned by this authenticated identity.
                val names = dataStore.dataModelsById.values.map { it.Meta.name }
                val pendingModels = if (names.isEmpty()) listOf(null) else names
                val allowPending = pendingModels.all { name -> call.authorize(config, principal, RemoteStoreOperation.StateBackup,
                    modelName = name, respondOnFailure = false) }
                stateCaptures.cancel(id, principal.id, allowPending)
                call.respondBytes(RemoteStoreProtocol.restoreVersionAcknowledgement, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }

        post(RemoteStoreProtocol.stateRestorePath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                val target = (dataStore as? StateBackupDataStore)?.takeIf { it.supportsStateBackup }
                    ?: throw RequestValidationException(HttpStatusCode.NotImplemented, "State restore is unsupported")
                if (dataStore.keepAllVersions) throw RequestValidationException(HttpStatusCode.BadRequest, "State restore requires history disabled")
                requireSchemaBinding(call)
                requireRequestContentType(call, RemoteStoreProtocol.stateArchiveContentType)
                val bytes = readRequestBytes(call, "state-restore", limits, MAX_STATE_BATCH_ARCHIVE_BYTES)
                val chunk = decodeRequest("state-restore") { decodeStateRestoreBatch(dataStore.dataModelsById, bytes) }
                if (!call.authorize(config, principal, RemoteStoreOperation.StateRestore, modelName = chunk.modelName)) return@respondValidationErrors
                val changes = chunk.records.flatMap { record -> buildList {
                    add(ObjectCreate)
                    addAll(record.values.toChanges())
                    if (record.isDeleted) add(ObjectSoftDeleteChange(true))
                } }
                for (type in changeRequestTypes(changes)) {
                    if (!call.authorize(config, principal, RemoteStoreOperation.ProcessUpdate, type, chunk.modelName)) return@respondValidationErrors
                }
                val model = dataStore.dataModelsById.values.single { it.Meta.name == chunk.modelName }
                target.restoreStateVersion(model, chunk.records, chunk.allocations)
                call.respondBytes(RemoteStoreProtocol.restoreVersionAcknowledgement, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }

        post(RemoteStoreProtocol.restoreTargetEmptyPath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                checkOptionalSchemaBinding(call)
                val modelName = call.request.queryParameters["model"]
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Missing model")
                if (!call.authorize(config, principal, RemoteStoreOperation.Execute, RequestType.Scan, modelName)) return@respondValidationErrors
                if (!info.supportsRestoreTargetEmptiness) {
                    throw RequestValidationException(HttpStatusCode.NotImplemented, "Restore target emptiness verification is unsupported")
                }
                val model = dataStore.dataModelIdsByString[modelName]?.let(dataStore.dataModelsById::get)
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Unknown restore target model")
                try {
                    dataStore.verifyEmptyRestoreTarget(model)
                } catch (error: Exception) {
                    if (error !is RequestException && !error.isRestoreTargetConflict()) throw error
                    throw RequestValidationException(HttpStatusCode.Conflict, "Restore target model is not empty or contains inconsistent stored records")
                }
                call.respondBytes(RemoteStoreProtocol.restoreTargetVerificationAcknowledgement, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }.apply {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        post(RemoteStoreProtocol.restoreTargetAbsencePath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                checkOptionalSchemaBinding(call)
                val modelName = call.request.queryParameters["model"]
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Missing model")
                if (!call.authorize(config, principal, RemoteStoreOperation.Execute, RequestType.Get, modelName) ||
                    !call.authorize(config, principal, RemoteStoreOperation.ProcessUpdate, RequestType.Add, modelName)
                ) return@respondValidationErrors
                val target = dataStore.restoreTargetAbsenceVerifier?.takeIf { info.supportsRestoreTargetAbsence }
                    ?: throw RequestValidationException(HttpStatusCode.NotImplemented, "Restore target verification is unsupported")
                val model = dataStore.dataModelIdsByString[modelName]?.let(dataStore.dataModelsById::get)
                    ?: throw RequestValidationException(HttpStatusCode.BadRequest, "Unknown restore target model")
                val withoutVersions = call.request.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
                    ?.equals(RemoteStoreProtocol.restoreTargetCreationsContentType, ignoreCase = true) != true
                val verify: suspend () -> Unit = if (withoutVersions) {
                    requireRequestContentType(call, RemoteStoreProtocol.restoreTargetKeysContentType)
                    val maxBytes = RestoreTargetKeysTransportCodec.maxPayloadBytes(model, MAX_REQUEST_BODY_BYTES)
                    val bytes = readRequestBytes(call, "restore-target-absence", limits, maxBytes)
                    val keys = decodeRequest("restore-target-absence") {
                        RestoreTargetKeysTransportCodec.decode(model, bytes, maxBytes)
                    }
                    suspend { target.verifyRestoreTargetAbsence(model, keys) }
                } else {
                    val creationVerifier = (target as? RestoreTargetCreationVerifier)?.takeIf { info.supportsRestoreTargetCreation }
                        ?: throw RequestValidationException(HttpStatusCode.NotImplemented, "Restore creation verification is unsupported")
                    val maxBytes = RestoreTargetCreationTransportCodec.maxPayloadBytes(model, MAX_REQUEST_BODY_BYTES)
                    val bytes = readRequestBytes(call, "restore-target-absence", limits, maxBytes)
                    val versions = decodeRequest("restore-target-absence") {
                        RestoreTargetCreationTransportCodec.decode(model, bytes, maxBytes)
                    }
                    suspend { creationVerifier.verifyRestoreTargetCreation(model, versions) }
                }
                try {
                    verify()
                } catch (error: Exception) {
                    if (!error.isRestoreTargetConflict()) throw error
                    throw RequestValidationException(HttpStatusCode.Conflict, "Restore target has conflicting record data or deletion metadata")
                }
                call.respondBytes(RemoteStoreProtocol.restoreTargetVerificationAcknowledgement, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }.apply {
            install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }

        post(RemoteStoreProtocol.restoreVersionPath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                val target = dataStore as? VersionedRestoreDataStore
                val capabilities = target?.restoreCapabilities ?: throw RequestValidationException(HttpStatusCode.NotImplemented, "Atomic version-group restore is unsupported")
                requireRequestContentType(call, RemoteStoreProtocol.schemaBoundUpdateContentType)
                requireSchemaBinding(call)
                val bytes = readRequestBytes(call, "restore-version", limits)
                val context = createRequestContext(dataStore).also { it.rejectUnknownProtoBufFields = true }
                val request = decodeRequest("restore-version") {
                    RestoreVersionTransportCodec.decode(bytes, context, MAX_REQUEST_BODY_BYTES, capabilities)
                }
                for ((model, types) in request.requiredRequestTypes()) {
                    val authorized = if (types.isEmpty()) config.authorizer == null else types.all { type ->
                        call.authorize(config, principal, RemoteStoreOperation.ProcessUpdate, type, model.Meta.name, respondOnFailure = false)
                    }
                    if (!authorized) throw RequestValidationException(HttpStatusCode.Forbidden, "Remote restore operation is not authorized")
                }
                target.restoreVersion(request)
                call.respondBytes(RemoteStoreProtocol.restoreVersionAcknowledgement, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }

        post(RemoteStoreProtocol.processUpdatePath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                requireRequestContentType(call, RemoteStoreProtocol.schemaBoundUpdateContentType)
                requireSchemaBinding(call)
                val requestBytes = readRequestBytes(call, "process-update", limits)
                val requestContext = createRequestContext(dataStore).also { it.rejectUnknownProtoBufFields = true }
                val decodedUpdateRequest = decodeRequest(
                    operation = "process-update",
                    decode = { RemoteStoreCodec.decode(UpdateResponse.Serializer, requestBytes, requestContext) },
                )
                @Suppress("UNCHECKED_CAST")
                val updateRequest = decodedUpdateRequest as UpdateResponse<IsRootDataModel>
                try {
                    requireSafeUpdateVersion(updateRequest.update)
                } catch (error: RequestException) {
                    throw RequestValidationException(
                        HttpStatusCode.BadRequest,
                        error.message ?: "Remote process-update version is unsafe",
                    )
                }
                val requestTypes = when (val update = updateRequest.update) {
                    is AdditionUpdate<*> -> setOf(RequestType.Add)
                    is ChangeUpdate<*> -> changeRequestTypes(update.changes)
                    is RemovalUpdate<*> -> setOf(RequestType.Delete)
                    is InitialChangesUpdate<*> -> update.changes
                        .flatMap { it.changes }
                        .flatMapTo(mutableSetOf()) { versionedChanges ->
                            changeRequestTypes(versionedChanges.changes)
                        }
                    else -> emptySet()
                }
                val authorized = if (requestTypes.isEmpty()) {
                    config.authorizer == null
                } else {
                    requestTypes.all { requestType ->
                        call.authorize(
                            config = config,
                            principal = principal,
                            operation = RemoteStoreOperation.ProcessUpdate,
                            requestType = requestType,
                            modelName = updateRequest.dataModel.Meta.name,
                            respondOnFailure = false,
                        )
                    }
                }
                val response = if (authorized) {
                    dataStore.processUpdate(updateRequest)
                } else {
                    val result = authorizationFailureForUpdate(updateRequest)
                        ?: throw RequestValidationException(
                            HttpStatusCode.Forbidden,
                            "Remote process-update operation is not authorized"
                        )
                    ProcessResponse(
                        version = updateRequest.update.version,
                        result = result,
                    )
                }
                val responseContext = RequestContext(requestContext.definitionsContext, dataModel = updateRequest.dataModel)
                val remoteResponse = RemoteProcessResponse(
                    response.version,
                    redactMutationResponse(response.result, config.authorizer, principal) as IsDataModelResponse<*>,
                )
                val responseBytes = RemoteStoreCodec.encode(RemoteProcessResponse.Serializer, remoteResponse, responseContext, MAX_FRAME_SIZE_BYTES)
                if (responseBytes.isEmpty()) {
                    throw IllegalStateException("Remote process-update response cannot be empty")
                }
                if (responseBytes.size > MAX_FRAME_SIZE_BYTES) {
                    throw IllegalStateException(
                        "Remote process-update response exceeds max size: ${responseBytes.size} > $MAX_FRAME_SIZE_BYTES"
                    )
                }
                call.respondBytes(responseBytes, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }

        post(RemoteStoreProtocol.migrationsPath) {
            val principal = call.authenticate(config) ?: return@post
            call.respondValidationErrors {
                requireRequestContentType(call, RemoteStoreProtocol.contentType)
                val admin = dataStore as? MigrationAdmin
                    ?: throw RequestValidationException(
                        HttpStatusCode.NotImplemented,
                        "This store does not expose migration administration"
                    )
                val request = try {
                    RemoteMigrationAdminCodec.decodeRequest(readRequestBytes(call, "migration administration", limits))
                } catch (error: IllegalArgumentException) {
                    throw RequestValidationException(
                        HttpStatusCode.BadRequest,
                        error.message ?: "Invalid migration administration request",
                    )
                }
                val modelId = request.modelId
                val modelName = modelId?.let { dataStore.dataModelsById[it]?.Meta?.name }
                if (
                    modelId != null &&
                    modelName == null
                ) {
                    throw RequestValidationException(HttpStatusCode.BadRequest, "Unknown model id `$modelId`")
                }
                if (
                    !call.authorize(
                        config = config,
                        principal = principal,
                        operation = request.operation.toAuthorizationOperation(),
                        modelName = modelName,
                    )
                ) return@respondValidationErrors

                val response = when (request.operation) {
                    RemoteMigrationOperation.Status -> RemoteMigrationResponse(
                        statuses = admin.getMigrationStatuses(),
                        metrics = admin.getMigrationMetrics(),
                    )
                    RemoteMigrationOperation.Pause -> RemoteMigrationResponse(
                        accepted = admin.requestMigrationPause(request.requireModelId()),
                    )
                    RemoteMigrationOperation.Resume -> RemoteMigrationResponse(
                        accepted = admin.requestMigrationResume(request.requireModelId()),
                    )
                    RemoteMigrationOperation.Cancel -> RemoteMigrationResponse(
                        accepted = admin.requestMigrationCancel(
                            request.requireModelId(),
                            request.reason?.takeIf(String::isNotBlank) ?: "Canceled by remote operator",
                        ),
                    )
                }
                val responseBytes = try {
                    RemoteMigrationAdminCodec.encodeResponse(response, MAX_MIGRATION_ADMIN_RESPONSE_BYTES)
                } catch (error: RemoteMigrationResponseTooLargeException) {
                    throw RequestValidationException(
                        HttpStatusCode.PayloadTooLarge,
                        error.message ?: "Migration administration response is too large",
                    )
                }
                call.respondBytes(responseBytes, ContentType.parse(RemoteStoreProtocol.contentType))
            }
        }
    }
}

private fun RemoteMigrationOperation.toAuthorizationOperation(): RemoteStoreOperation = when (this) {
    RemoteMigrationOperation.Status -> RemoteStoreOperation.MigrationStatus
    RemoteMigrationOperation.Pause -> RemoteStoreOperation.MigrationPause
    RemoteMigrationOperation.Resume -> RemoteStoreOperation.MigrationResume
    RemoteMigrationOperation.Cancel -> RemoteStoreOperation.MigrationCancel
}

private fun RemoteMigrationRequest.requireModelId(): UInt =
    modelId ?: throw RequestValidationException(
        HttpStatusCode.BadRequest,
        "Migration control operation requires a model id",
    )

private suspend fun ApplicationCall.authenticate(
    config: RemoteStoreServerConfig,
): RemoteStorePrincipal? {
    val principal = resolvePrincipal(config)
    if (principal == null) {
        response.header(HttpHeaders.Connection, "close")
        respondText("Unauthorized", status = HttpStatusCode.Unauthorized)
    }
    return principal
}

private suspend fun ApplicationCall.resolvePrincipal(
    config: RemoteStoreServerConfig,
): RemoteStorePrincipal? {
    val supplied = request.headers[HttpHeaders.Authorization]
    return when {
        config.authenticator != null -> config.authenticator.authenticate(supplied)
        config.bearerToken != null && supplied != null &&
            bearerTokenMatches(supplied, config.bearerToken) ->
            RemoteStorePrincipal("bearer")
        config.bearerToken == null -> RemoteStorePrincipal("anonymous")
        else -> null
    }
}

private data class PreparedExecuteRequest(
    val request: IsTransportableRequest<*>,
    val executableRequest: IsTransportableRequest<*>,
    val storeRequest: IsStoreRequest<IsRootDataModel, IsResponse>?,
    val authorized: Boolean,
)

private suspend fun ApplicationCall.prepareExecuteRequest(
    rawRequest: Any,
    config: RemoteStoreServerConfig,
    principal: RemoteStorePrincipal,
): PreparedExecuteRequest {
    val request = resolveRequest(rawRequest, operation = "execute")
    val executableRequest = if (request is CollectRequest<*, *>) request.request else request
    validateRequestWork(executableRequest)
    if (executableRequest is TransactionRequest) {
        val members = executableRequest.requests + executableRequest.initialGuards
        val authorized = if (members.isEmpty()) {
            authorize(config, principal, RemoteStoreOperation.Execute, RequestType.Transaction, respondOnFailure = false)
        } else members.all { member ->
            validateRequestWork(member)
            authorizeRequestModels(config, principal, RemoteStoreOperation.Execute, member, member.dataModel.Meta.name)
        }
        return PreparedExecuteRequest(request, executableRequest, null, authorized)
    }
    if (executableRequest is AtomicRequest) {
        val authorized = (executableRequest.requests + executableRequest.guards).all { member ->
            validateRequestWork(member)
            authorizeRequestModels(config, principal, RemoteStoreOperation.Execute, member, member.dataModel.Meta.name)
        }
        return PreparedExecuteRequest(request, executableRequest, null, authorized)
    }
    @Suppress("UNCHECKED_CAST")
    val storeRequest = executableRequest as? IsStoreRequest<IsRootDataModel, IsResponse>
        ?: throw RequestValidationException(
            HttpStatusCode.BadRequest,
            "Remote execute only accepts store requests",
        )
    return PreparedExecuteRequest(
        request = request,
        executableRequest = executableRequest,
        storeRequest = storeRequest,
        authorized = authorizeRequestModels(
            config = config,
            principal = principal,
            operation = RemoteStoreOperation.Execute,
            request = executableRequest,
            primaryModelName = storeRequest.dataModel.Meta.name,
        ),
    )
}

private fun RequestType?.isMutationRequestType(): Boolean = when (this) {
    RequestType.Add, RequestType.Change, RequestType.Delete, RequestType.Atomic, RequestType.Transaction -> true
    else -> false
}

private fun RequestType.isMutationOrCollectRequestType(): Boolean =
    isMutationRequestType() || this == RequestType.Collect

private fun bearerTokenMatches(authorization: String, bearerToken: String): Boolean {
    val separator = authorization.indexOf(' ')
    return separator > 0 &&
        authorization.substring(0, separator).equals("Bearer", ignoreCase = true) &&
        constantTimeEquals(authorization.substring(separator + 1), bearerToken)
}

private suspend fun ApplicationCall.authorize(
    config: RemoteStoreServerConfig,
    principal: RemoteStorePrincipal,
    operation: RemoteStoreOperation,
    requestType: RequestType? = null,
    modelName: String? = null,
    respondOnFailure: Boolean = true,
): Boolean {
    val authorized = config.authorizer?.authorize(
        RemoteStoreAuthorizationRequest(
            principal = principal,
            operation = operation,
            requestType = requestType,
            modelName = modelName,
        )
    ) ?: true
    if (!authorized && respondOnFailure) {
        response.header(HttpHeaders.Connection, "close")
        respondText("Forbidden", status = HttpStatusCode.Forbidden)
    }
    return authorized
}

private suspend fun ApplicationCall.authorizeRequestModels(
    config: RemoteStoreServerConfig,
    principal: RemoteStorePrincipal,
    operation: RemoteStoreOperation,
    request: Any,
    primaryModelName: String,
    respondOnFailure: Boolean = false,
): Boolean {
    val requestType = (request as? IsTransportableRequest<*>)?.requestType
    if (
        !authorize(
            config = config,
            principal = principal,
            operation = operation,
            requestType = requestType,
            modelName = primaryModelName,
            respondOnFailure = respondOnFailure,
        )
    ) return false

    // A ChangeRequest can contain a deletion (or creation). Apply the same semantic
    // permissions as update ingestion, including requests unwrapped from Collect.
    if (request is ChangeRequest<*>) {
        val changeTypes = changeRequestTypes(request.objects.flatMap { it.changes })
        for (changeType in changeTypes) {
            if (changeType == requestType) continue
            if (!authorize(config, principal, operation, changeType, primaryModelName, respondOnFailure)) return false
        }
    }

    val referencedModelNames = (request as? IsFetchRequest<*, *>)
        ?.let { fetchRequest ->
            fetchRequest.where?.referencedModelNames(fetchRequest.dataModel)
        }
        .orEmpty()
    for (referencedModelName in referencedModelNames) {
        if (referencedModelName == primaryModelName) continue
        if (
            !authorize(
                config = config,
                principal = principal,
                operation = operation,
                requestType = requestType,
                modelName = referencedModelName,
                respondOnFailure = respondOnFailure,
            )
        ) return false
    }
    return true
}

private fun validateRequestWork(request: Any) {
    val fetchRequest = request as? IsFetchRequest<*, *> ?: return
    fetchRequest.where?.validateFilterWork(MAX_FILTER_WORK)
    fetchRequest.aggregations?.validateWork()
}

private fun Aggregations.validateWork() {
    val pending = ArrayDeque<Aggregations>().apply { addLast(this@validateWork) }
    var remaining = MAX_AGGREGATION_COUNT
    while (pending.isNotEmpty()) {
        val aggregations = pending.removeLast().namedAggregations
        if (aggregations.size > remaining) {
            throw RequestValidationException(
                HttpStatusCode.PayloadTooLarge,
                "Remote query aggregation count exceeds max size: $MAX_AGGREGATION_COUNT",
            )
        }
        remaining -= aggregations.size
        for (aggregation in aggregations.values) {
            val nested = when (aggregation) {
                is DateHistogram<*> -> aggregation.aggregations
                is EnumValues<*> -> aggregation.aggregations
                is Types<*> -> aggregation.aggregations
                else -> null
            }
            if (nested != null) pending.addLast(nested)
        }
    }
}

private fun IsFilter.validateFilterWork(maxWork: Int) {
    val pending = mutableListOf(this)
    var work = 0
    while (pending.isNotEmpty()) {
        val filter = pending.removeLast()
        val currentWork = when (filter) {
            is IsFilterList -> {
                pending.addAll(filter.filters)
                1
            }
            is ValueIn -> filter.referenceValuePairs.sumOf { maxOf(1, it.values.size) }
            is Matches -> maxOf(1, filter.nameValuePairs.size)
            is MatchesPrefix -> maxOf(1, filter.nameValuePairs.size)
            is MatchesRegEx -> {
                filter.nameRegexPairs.forEach { it.regex.requireSafeRemoteRegex() }
                maxOf(1, filter.nameRegexPairs.size)
            }
            is RegEx -> {
                filter.referenceValuePairs.forEach { it.regex.requireSafeRemoteRegex() }
                maxOf(1, filter.referenceValuePairs.size)
            }
            is GeoWithinPolygon -> maxOf(1, filter.vertices.size)
            is IsReferenceAnyPairsFilter<*> -> maxOf(1, filter.referenceValuePairs.size)
            is Exists -> maxOf(1, filter.references.size)
            else -> 1
        }
        if (work > maxWork - currentWork) {
            throw RequestValidationException(
                HttpStatusCode.PayloadTooLarge,
                "Remote query filter work exceeds max size: more than $maxWork",
            )
        }
        work += currentWork
    }
}

private fun Regex.requireSafeRemoteRegex() {
    if (!isSafeRemoteRegex()) {
        throw RequestValidationException(
            HttpStatusCode.BadRequest,
            "Remote regular expression exceeds the bounded grammar; use a simple pattern, Matches or MatchesPrefix",
        )
    }
}

private fun IsFilter.referencedModelNames(dataModel: IsRootDataModel): Set<String> {
    val references = mutableListOf<AnyPropertyReference>()
    val pending = mutableListOf(this)
    while (pending.isNotEmpty()) {
        when (val filter = pending.removeLast()) {
            is IsFilterList -> pending.addAll(filter.filters)
            is IsReferenceAnyPairsFilter<*> -> filter.referenceValuePairs.forEach { references += it.reference }
            is Exists -> references += filter.references
            is GeoWithinBox -> references += filter.reference
            is GeoWithinRadius -> references += filter.reference
            is GeoWithinPolygon -> references += filter.reference
            is Matches -> filter.nameValuePairs.forEach { pair ->
                references += dataModel.requireNamedSearchIndexReferences(pair.name)
            }
            is MatchesPrefix -> filter.nameValuePairs.forEach { pair ->
                references += dataModel.requireNamedSearchIndexReferences(pair.name)
            }
            is MatchesRegEx -> filter.nameRegexPairs.forEach { pair ->
                references += dataModel.requireNamedSearchIndexReferences(pair.name)
            }
        }
    }

    return buildSet {
        references.forEach { reference ->
            reference.unwrap().dropLast(1).forEach { part ->
                if (part is ObjectReferencePropertyReference<*, *, *, *>) {
                    add(part.propertyDefinition.dataModel.Meta.name)
                }
            }
        }
    }
}

private fun IsRootDataModel.requireNamedSearchIndexReferences(name: String): List<AnyPropertyReference> {
    val namedIndex = namedSearchIndex(name) ?: throw unauthorizedNamedSearchIndex()
    return namedIndex.references.map { indexReference ->
        indexReference.toPropertyReferenceOrNull() ?: throw unauthorizedNamedSearchIndex()
    }
}

private tailrec fun IsIndexablePropertyReference<String>.toPropertyReferenceOrNull(): AnyPropertyReference? =
    when (this) {
        is Normalize -> reference.toPropertyReferenceOrNull()
        is Split -> reference.toPropertyReferenceOrNull()
        is Reversed -> reference
        is IsPropertyReference<*, *, *> -> this
        else -> null
    }

private fun unauthorizedNamedSearchIndex() = RequestValidationException(
    HttpStatusCode.Forbidden,
    "Remote query named search index is not authorized",
)

private fun constantTimeEquals(left: String, right: String): Boolean {
    val leftBytes = left.encodeToByteArray()
    val rightBytes = right.encodeToByteArray()
    var difference = leftBytes.size xor rightBytes.size
    val length = maxOf(leftBytes.size, rightBytes.size)
    for (index in 0 until length) {
        val leftByte = leftBytes.getOrElse(index) { 0 }
        val rightByte = rightBytes.getOrElse(index) { 0 }
        difference = difference or (leftByte.toInt() xor rightByte.toInt())
    }
    return difference == 0
}

private fun authorizationFailure(
    request: IsStoreRequest<IsRootDataModel, IsResponse>,
): IsResponse? = when (request) {
    is AddRequest<*> -> {
        @Suppress("UNCHECKED_CAST")
        request as AddRequest<IsRootDataModel>
        AddResponse(
            request.dataModel,
            List(request.objects.size) { AuthFail<IsRootDataModel>() },
        )
    }
    is ChangeRequest<*> -> {
        @Suppress("UNCHECKED_CAST")
        request as ChangeRequest<IsRootDataModel>
        ChangeResponse(
            request.dataModel,
            List(request.objects.size) { AuthFail<IsRootDataModel>() },
        )
    }
    is DeleteRequest<*> -> {
        @Suppress("UNCHECKED_CAST")
        request as DeleteRequest<IsRootDataModel>
        DeleteResponse(
            request.dataModel,
            List(request.keys.size) { AuthFail<IsRootDataModel>() },
        )
    }
    else -> null
}

private fun authorizationFailureForUpdate(
    request: UpdateResponse<IsRootDataModel>,
): IsDataModelResponse<IsRootDataModel>? = when (request.update) {
    is AdditionUpdate<*> -> AddResponse(
        request.dataModel,
        listOf(AuthFail()),
    )
    is ChangeUpdate<*> -> ChangeResponse(
        request.dataModel,
        listOf(AuthFail()),
    )
    is RemovalUpdate<*> -> DeleteResponse(
        request.dataModel,
        listOf(AuthFail()),
    )
    else -> null
}

private fun resolveRequest(rawRequest: Any, operation: String): IsTransportableRequest<*> = when (rawRequest) {
    is IsTransportableRequest<*> -> rawRequest
    is ObjectValues<*, *> -> try {
        rawRequest.toDataObject() as IsTransportableRequest<*>
    } catch (error: Throwable) {
        error.rethrowIfFatal()
        if (error is RequestAdmissionException) throw RequestValidationException(HttpStatusCode.BadRequest, error.message.orEmpty())
        throw RequestValidationException(
            HttpStatusCode.BadRequest,
            "Remote $operation request contains invalid transportable payload",
            mayNeedCollectedResult = true,
        )
    }
    else -> throw RequestValidationException(
        HttpStatusCode.BadRequest,
        "Remote $operation request contains unsupported payload type `${rawRequest::class.simpleName}`"
    )
}

private fun Throwable.isSubscriptionGap() =
    this is UpdateStreamGapException || this is UpdateListenerOverflowException

private fun stateCaptureId(call: ApplicationCall): String =
    Uuid.parse(requireNotNull(call.request.queryParameters["captureId"]) { "Missing capture identity" }).toString()

private fun Exception.isRestoreTargetConflict() =
    this is StorageException || this is RemoteHttpStatusException && status == HttpStatusCode.Conflict

private fun buildRemoteStoreInfo(dataStore: IsDataStore): RemoteStoreInfo {
    val orderedModels = dataStore.dataModelsById.entries.sortedBy { it.key }
    val definitions = RemoteDataStore.collectDefinitions(orderedModels.map { it.value })
    val modelIds = orderedModels.map { (id, model) ->
        RemoteStoreModelId(id = id, name = model.Meta.name)
    }
    return RemoteStoreInfo(
        definitions = definitions,
        modelIds = modelIds,
        keepAllVersions = dataStore.keepAllVersions,
        keepUpdateHistoryIndex = dataStore.keepUpdateHistoryIndex,
        supportsFuzzyQualifierFiltering = dataStore.supportsFuzzyQualifierFiltering,
        supportsSubReferenceFiltering = dataStore.supportsSubReferenceFiltering,
        supportsSnapshotVersion = dataStore.supportsSnapshotVersion,
        supportsAtomicRequests = dataStore.supportsAtomicRequests,
        atomicCapabilities = dataStore.atomicCapabilities ?: (dataStore as? VersionedRestoreDataStore)?.restoreCapabilities,
        transactionCapabilities = dataStore.transactionCapabilities,
        supportsVersionedRestore = (dataStore as? VersionedRestoreDataStore)?.restoreCapabilities != null,
        supportsStateBackup = dataStore.supportsStateBackup,
        supportsHistoryAllocations = dataStore.keepAllVersions && (dataStore as? HistoryBackupAllocationSource)?.supportsHistoryAllocations == true,
        supportsHistoryBackupCoverage = dataStore.keepAllVersions && (dataStore as? HistoryBackupCoverage)?.supportsHistoryBackupCoverage == true,
        supportsRestoreTargetAbsence = dataStore.keepAllVersions && dataStore.restoreTargetAbsenceVerifier?.supportsRestoreTargetAbsence == true,
        supportsRestoreTargetCreation = dataStore.keepAllVersions &&
            (dataStore.restoreTargetAbsenceVerifier as? RestoreTargetCreationVerifier)?.supportsRestoreTargetCreation == true,
        supportsRestoreTargetEmptiness = dataStore.supportsRestoreTargetEmptiness,
        supportsMapValueGraphs = true,
        supportsScanPages = dataStore is ScanPageStore,
        supportsRetainedDeletedLifetimes = dataStore.retainsHardDeletedHistory,
        valueStorageFormat = if (dataStore.dataModelsById.values.any { it.hasLegacyTransportStorage() }) StorageFormat.CURRENT.toUInt() else 1u,
    )
}

private fun createRequestContext(dataStore: IsDataStore): RequestContext {
    val dataModels = dataStore.dataModelsById.values.associateBy { it.Meta.name }
    val context = DefinitionsContext(dataModels = dataModels.mapValues { DataModelReference(it.value) }.toMutableMap())
    return RequestContext(context).also {
        it.remainingProtoBufFields = 100_000
        it.validateRegexPattern = { pattern ->
            if (!pattern.isSafeRemoteRegexPattern()) throw RequestAdmissionException(
                "Remote regular expression exceeds the bounded grammar; use a simple pattern, Matches or MatchesPrefix"
            )
        }
    }
}

private suspend fun readRequestBytes(
    call: ApplicationCall,
    operation: String,
    limits: RemoteStoreServerLimits,
    maxBytes: Int = MAX_REQUEST_BODY_BYTES,
): ByteArray {
    val rawContentLength = call.request.headers[HttpHeaders.ContentLength]
    val contentLength = rawContentLength?.toLongOrNull()
    if (rawContentLength != null && contentLength == null) {
        throw RequestValidationException(
            HttpStatusCode.BadRequest,
            "Remote $operation request has invalid Content-Length header"
        )
    }
    if (contentLength != null) {
        if (contentLength < 0L) {
            throw RequestValidationException(
                HttpStatusCode.BadRequest,
                "Remote $operation request has invalid Content-Length header"
            )
        }
        if (contentLength == 0L) {
            throw RequestValidationException(HttpStatusCode.BadRequest, "Remote $operation request payload cannot be empty")
        }
        if (contentLength > maxBytes.toLong()) {
            throw RequestValidationException(
                HttpStatusCode.PayloadTooLarge,
                "Remote $operation request payload exceeds max size: $contentLength > $maxBytes"
            )
        }
    }
    val bytes = try {
        withTimeout(limits.requestBodyReadTimeoutMillis) {
            call.receiveChannel()
                .readBuffer(maxBytes.toLong() + 1L)
                .readByteArray()
        }
    } catch (_: TimeoutCancellationException) {
        throw RequestValidationException(
            HttpStatusCode.RequestTimeout,
            "Remote $operation request body read timed out",
        )
    }
    if (bytes.isEmpty()) {
        throw RequestValidationException(HttpStatusCode.BadRequest, "Remote $operation request payload cannot be empty")
    }
    if (bytes.size > maxBytes) {
        throw RequestValidationException(
            HttpStatusCode.PayloadTooLarge,
            "Remote $operation request payload exceeds max size: ${bytes.size} > $maxBytes"
        )
    }
    return bytes
}

private fun requestMediaType(call: ApplicationCall): String? =
    call.request.headers[HttpHeaders.ContentType]
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase()

private fun requireRequestContentType(call: ApplicationCall, expected: String) {
    if (requestMediaType(call) != expected.lowercase()) {
        throw RequestValidationException(
            HttpStatusCode.UnsupportedMediaType,
            "Content-Type must be `$expected`"
        )
    }
}

private inline fun <T> decodeRequest(operation: String, decode: () -> T): T {
    return try {
        decode()
    } catch (error: Throwable) {
        error.rethrowIfFatal()
        if (error is RequestAdmissionException) throw RequestValidationException(HttpStatusCode.BadRequest, error.message.orEmpty())
        throw RequestValidationException(HttpStatusCode.BadRequest, "Remote $operation payload is invalid")
    }
}

private class RequestValidationException(
    val status: HttpStatusCode,
    override val message: String,
    val mayNeedCollectedResult: Boolean = false,
) : IllegalArgumentException(message)

private class MutationOutcomeUnknownException(cause: Throwable) : IllegalStateException(cause)

private class OversizedHistoryResponse(message: String) : RequestException(message), DataStoreReadBudgetExceeded

private class PartialBatchRequestException(
    val completedRequestCount: Int,
    val failure: Throwable,
) : IllegalStateException(failure)

private val RemoteStoreCallAdmissionPermitKey = AttributeKey<RequestAdmissionPermit>("RemoteStoreCallAdmissionPermit")

private class RequestAdmission(maxConcurrentRequests: Int) {
    private val permits = maxConcurrentRequests.takeIf { it > 0 }?.let(::Semaphore)

    fun tryAcquire(): RequestAdmissionPermit? =
        permits?.takeIf { it.tryAcquire() }?.let(::RequestAdmissionPermit)
}

private class RequestAdmissionPermit(
    private val permits: Semaphore,
) {
    private val deferred = atomic(false)
    private val released = atomic(false)

    fun deferRelease() {
        deferred.value = true
    }

    fun releaseUnlessDeferred() {
        if (!deferred.value) release()
    }

    fun release() {
        if (released.compareAndSet(expect = false, update = true)) {
            permits.release()
        }
    }
}

private const val MAX_REQUEST_BODY_BYTES = 16 * 1024 * 1024
private const val MAX_FRAME_SIZE_BYTES = 16 * 1024 * 1024
private const val MAX_BATCH_RESPONSE_BODY_BYTES = 64 * 1024 * 1024
private const val MAX_EXECUTE_REQUESTS = 256
private const val MAX_FILTER_WORK = 1_024
private const val MAX_AGGREGATION_COUNT = 128

private suspend inline fun ApplicationCall.respondValidationErrors(
    crossinline block: suspend () -> Unit,
) {
    try {
        block()
    } catch (error: RequestValidationException) {
        response.header(HttpHeaders.Connection, "close")
        respondText(error.message, status = error.status)
    } catch (error: PartialBatchRequestException) {
        response.header(RemoteStoreProtocol.completedRequestCountHeader, error.completedRequestCount.toString())
        when (val cause = error.failure) {
            is RequestValidationException -> {
                response.header(HttpHeaders.Connection, "close")
                respondText(cause.message, status = cause.status)
            }
            is RequestException -> respondText(cause.message ?: "Remote request is invalid", status = HttpStatusCode.BadRequest)
            else -> respondText(
                "Remote execute response could not be encoded",
                status = HttpStatusCode.InternalServerError,
            )
        }
    } catch (error: RequestException) {
        if (error is DataStoreReadBudgetExceeded) {
            response.header(RemoteStoreProtocol.readBudgetExceededHeader, RemoteStoreProtocol.readBudgetExceededVersion)
        }
        val status = if (error is OversizedHistoryResponse) HttpStatusCode.PayloadTooLarge else HttpStatusCode.BadRequest
        respondText(error.message ?: "Remote request is invalid", status = status)
    } catch (_: MutationOutcomeUnknownException) {
        response.header(RemoteStoreProtocol.mutationOutcomeHeader, "unknown")
        respondText(
            "Remote mutation may have committed, but its response could not be encoded",
            status = HttpStatusCode.InternalServerError,
        )
    }
}
