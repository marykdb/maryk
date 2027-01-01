package maryk.datastore.remote

import kotlin.uuid.Uuid

import maryk.core.properties.graph.IsPropRefGraph
import maryk.core.properties.graph.selectsEachMapValue
import maryk.core.query.ValuesWithMetaData

import maryk.core.properties.types.Key
import maryk.core.query.requests.ScanRequest
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.isPersistableModelName
import maryk.datastore.shared.ScanPageCapture
import maryk.datastore.shared.RowStreamStore
import maryk.datastore.shared.ScanPageProgress
import maryk.datastore.shared.ScanBatchStore
import maryk.datastore.shared.ScanPageStore
import maryk.datastore.shared.StateBackupDataStore
import maryk.datastore.shared.DataStoreReadBudgetExceeded
import maryk.datastore.shared.DataStoreStateBackupWriter
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.DataStoreStateBackupManifest
import maryk.datastore.shared.DataStoreStateBackupChunk
import maryk.datastore.shared.StateBackupAllocations

import maryk.core.exceptions.RequestException
import maryk.datastore.shared.VersionedRestoreDataStore
import maryk.datastore.shared.RestoreVersionRequest
import maryk.datastore.shared.RestoreVersionTransportCodec
import maryk.datastore.shared.RestoreTargetCreationVerifier
import maryk.datastore.shared.RestoreTargetCreationTransportCodec
import maryk.datastore.shared.RestoreTargetKeysTransportCodec
import maryk.datastore.shared.HistoryAllocationCollector
import maryk.datastore.shared.HistoryBackupAllocationSource
import maryk.datastore.shared.HistoryBackupAllocations
import maryk.datastore.shared.HistoryBackupCoverage
import maryk.datastore.shared.RetainedDeletedHistorySource
import maryk.datastore.shared.HardDeleteHistoryProvider
import maryk.datastore.shared.RetainedDeletedLifetime
import maryk.datastore.shared.validateRestoreVersion
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.HeadersBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.URLParserException
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readFully
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import maryk.datastore.shared.updates.OrderedOpeningMode
import maryk.datastore.shared.updates.OrderedReconnect
import maryk.datastore.shared.updates.OrderedScanStart
import maryk.datastore.shared.updates.QueryCheckpoint
import maryk.datastore.shared.updates.orderedScanStart
import maryk.datastore.shared.updates.UpdateStreamGapException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import maryk.lib.bytes.combineToByteArray
import maryk.core.definitions.Definitions
import maryk.core.definitions.MarykPrimitive
import maryk.core.definitions.PrimitiveType
import maryk.core.models.IsTypedObjectDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.migration.StorageFormat
import maryk.core.models.migration.hasLegacyTransportStorage
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.MigrationMetrics
import maryk.core.models.migration.MigrationRuntimeStatus
import maryk.core.models.migration.MigrationStatus
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.contextual.IsDataModelReference
import maryk.core.query.ContainsDefinitionsContext
import maryk.core.query.DefinitionsContext
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.RequestContext
import maryk.core.query.requests.CollectRequest
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.currentTransaction
import maryk.datastore.shared.isTransactionCommitReplay
import maryk.datastore.shared.transactionReceiptUnavailable
import maryk.datastore.shared.restoreTransactionGeneratedValues
import maryk.datastore.shared.restoreAtomicGeneratedValues
import maryk.datastore.shared.TransactionalDataStore
import maryk.core.query.requests.AtomicCapabilities
import maryk.datastore.shared.AtomicAbort
import maryk.datastore.shared.validateAtomicCounts
import maryk.datastore.shared.AtomicDataStore
import maryk.datastore.shared.CommittedResponseShape
import maryk.datastore.shared.requireMatchingAddAcknowledgements
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.IsTransportableRequest
import maryk.core.query.requests.RequestType
import maryk.core.query.requests.Requests
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.copyWithOwnedQuery
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.AddResponse
import maryk.core.query.requests.AddRequest
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.ChangesResponse
import maryk.core.query.responses.DeleteResponse
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsDataModelResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.core.properties.types.TypedValue
import maryk.core.values.ObjectValues
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ConditionalSnapshotVersionProvider
import maryk.datastore.shared.migration.MigrationAdmin
import maryk.datastore.shared.migration.MigrationAdminSnapshot
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.runCatchingNonFatal

private data class BatchRequestDescriptor(
    val responseModel: IsTypedObjectDataModel<in IsResponse, *, RequestContext, RequestContext>,
    val dataModel: IsRootDataModel,
    val models: List<IsRootDataModel> = listOf(dataModel),
    val commitShape: CommittedResponseShape? = null,
    val transactionRequest: TransactionRequest? = null,
    val atomicRequest: AtomicRequest? = null,
    val addExpectation: AddExpectation? = null,
)

private data class AddExpectation(val count: Int, val keys: List<Key<*>>?)

private class SshTunnelReconnect(
    private val config: RemoteSshConfig,
    private val target: SshTarget,
    private val factory: SshUnixSocketTunnelFactory,
) {
    fun reopenIfInactive(tunnel: SshTunnel): SshTunnel {
        if (tunnel.isActive) return tunnel
        tunnel.close()
        return try {
            factory.openUnix(config, target)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            error.rethrowIfFatal()
            throw RemoteFlowDisconnectedException("Remote store SSH tunnel reconnect failed", error)
        }
    }
}

class RemoteDataStore private constructor(
    private val httpClient: HttpClient,
    private val baseUrl: Url,
    private val definitionsContext: ContainsDefinitionsContext,
    private val listeners: RemoteListenerRegistry,
    private var sshTunnel: SshTunnel?,
    private val sshTunnelReconnect: SshTunnelReconnect?,
    private val updateSshSocketPath: (String?) -> Unit,
    private val ownsClient: Boolean,
    private val bearerToken: String?,
    private val flowRetryPolicy: RemoteFlowRetryPolicy,
    private val stateSchema: String?,
    private val initialInfoBytes: ByteArray,
    private val transactionReceiptStoreId: String?,
    override val dataModelsById: Map<UInt, IsRootDataModel>,
    override val keepAllVersions: Boolean,
    override val keepUpdateHistoryIndex: Boolean,
    override val supportsFuzzyQualifierFiltering: Boolean,
    override val supportsSubReferenceFiltering: Boolean,
    override val supportsSnapshotVersion: Boolean,
    override val supportsAtomicRequests: Boolean,
    override val atomicCapabilities: AtomicCapabilities?,
    override val transactionCapabilities: TransactionCapabilities?,
    override val restoreCapabilities: AtomicCapabilities? = null,
    override val supportsStateBackup: Boolean = false,
    override val supportsHistoryAllocations: Boolean = false,
    override val supportsHistoryBackupCoverage: Boolean = false,
    override val supportsRestoreTargetAbsence: Boolean = false,
    override val supportsRestoreTargetCreation: Boolean = false,
    override val supportsRestoreTargetEmptiness: Boolean = false,
    private val supportsRetainedDeletedLifetimes: Boolean?,
    private val supportsMapValueGraphs: Boolean,
    private val supportsScanPages: Boolean,
    private val supportsRowStream: Boolean,
) : IsDataStore, ScanBatchStore, ScanPageStore, RowStreamStore, MigrationAdmin, ConditionalSnapshotVersionProvider, AtomicDataStore, TransactionalDataStore, VersionedRestoreDataStore, StateBackupDataStore, HistoryBackupAllocationSource, HistoryBackupCoverage, RestoreTargetCreationVerifier, RetainedDeletedHistorySource, HardDeleteHistoryProvider {
    override val retainsHardDeletedHistory: Boolean? get() = if (keepAllVersions) supportsRetainedDeletedLifetimes else false
    private val streamingRequests = RemoteStreamingRequests()
    private val readSchema = atomic(stateSchema)
    private val readSchemaMutex = Mutex()
    private val definitionsMutex = Mutex()
    private val sshTunnelMutex = Mutex()
    private val localDataModelsByName = mutableMapOf<String, IsRootDataModel>()
    private val closed = atomic(false)

    override val dataModelIdsByString: Map<String, UInt> = buildMap {
        for ((id, model) in dataModelsById) put(model.Meta.name, id)
    }

    companion object {
        suspend fun connect(config: RemoteStoreConfig): RemoteDataStore =
            connect(config, allowInsecureBearerTransport = false)

        suspend fun connect(
            config: RemoteStoreConfig,
            allowInsecureBearerTransport: Boolean,
        ): RemoteDataStore {
            if (config.bearerToken != null && config.bearerToken.isBlank()) {
                throw IllegalArgumentException("Remote store bearer token cannot be blank.")
            }
            if (config.baseUrl != config.baseUrl.trim()) {
                throw IllegalArgumentException("Remote store base URL cannot contain leading or trailing whitespace.")
            }
            val trimmedBaseUrl = config.baseUrl.trim()
            if (trimmedBaseUrl.isEmpty()) {
                throw IllegalArgumentException("Remote store base URL cannot be blank.")
            }
            val baseUrl = try {
                Url(trimmedBaseUrl)
            } catch (error: URLParserException) {
                throw IllegalArgumentException("Remote store base URL is invalid: `${config.baseUrl}`", error)
            }
            validateBaseUrl(baseUrl)
            if (baseUrl.protocol != URLProtocol.HTTP && baseUrl.protocol != URLProtocol.HTTPS) {
                throw IllegalArgumentException("Remote store only supports http or https URLs.")
            }
            if (baseUrl.port !in 1..65535) {
                throw IllegalArgumentException("Remote store base URL port must be between 1 and 65535.")
            }

            if (config.ssh != null && config.httpClient != null) {
                throw IllegalArgumentException("SSH transport requires the private Unix socket HTTP client")
            }
            val sshSocketPath = atomic<String?>(null)
            val client = if (config.ssh != null) createSshHttpClient {
                sshSocketPath.value ?: throw IllegalStateException("SSH tunnel has no private socket")
            } else config.httpClient ?: createDefaultHttpClient()
            val ownsClient = config.httpClient == null
            var tunnel: SshTunnel? = null
            var tunnelReconnect: SshTunnelReconnect? = null
            return try {
                val effectiveUrl = if (config.ssh != null) {
                    validateSshConfig(config.ssh)
                    require(baseUrl.protocol != URLProtocol.HTTPS) {
                        "SSH tunneling over HTTPS is not supported because local forwarding cannot preserve TLS authority validation"
                    }
                    val target = resolveSshTarget(baseUrl, config.ssh)
                    val factory = config.sshTunnelFactory as? SshUnixSocketTunnelFactory
                        ?: throw IllegalArgumentException("SSH tunnel factory must provide a private Unix socket")
                    tunnel = factory.openUnix(config.ssh, target)
                    sshSocketPath.value = tunnel.socketPath
                    tunnelReconnect = SshTunnelReconnect(config.ssh, target, factory)
                    URLBuilder(baseUrl).apply {
                        host = "127.0.0.1"
                    }.build()
                } else {
                    baseUrl
                }
                if (
                    config.bearerToken != null &&
                    effectiveUrl.protocol == URLProtocol.HTTP &&
                    !effectiveUrl.host.isLoopbackIpLiteral() &&
                    !allowInsecureBearerTransport
                ) {
                    throw IllegalArgumentException(
                        "Remote store refuses a bearer token over public plaintext HTTP; " +
                            "use HTTPS, an SSH tunnel, or explicitly allow insecure bearer transport."
                    )
                }

                val infoResult = fetchInfo(client, effectiveUrl, config.bearerToken)
                val modelMap = buildModelMap(infoResult.info, infoResult.definitionsContext)
                require(modelMap.values.none { it.hasLegacyTransportStorage() } || infoResult.info.valueStorageFormat == StorageFormat.CURRENT.toUInt()) {
                    "Remote value transport format differs; upgrade the client and server together"
                }

                RemoteDataStore(
                    httpClient = client,
                    baseUrl = effectiveUrl,
                    definitionsContext = infoResult.definitionsContext,
                    listeners = RemoteListenerRegistry(),
                    sshTunnel = tunnel,
                    sshTunnelReconnect = tunnelReconnect,
                    updateSshSocketPath = { sshSocketPath.value = it },
                    ownsClient = ownsClient,
                    bearerToken = config.bearerToken,
                    flowRetryPolicy = config.flowRetryPolicy,
                    stateSchema = infoResult.stateSchema,
                    initialInfoBytes = infoResult.bytes,
                    transactionReceiptStoreId = infoResult.transactionReceiptStoreId,
                    dataModelsById = modelMap,
                    keepAllVersions = infoResult.info.keepAllVersions,
                    keepUpdateHistoryIndex = infoResult.info.keepUpdateHistoryIndex,
                    supportsFuzzyQualifierFiltering = infoResult.info.supportsFuzzyQualifierFiltering,
                    supportsSubReferenceFiltering = infoResult.info.supportsSubReferenceFiltering,
                    supportsSnapshotVersion = infoResult.info.supportsSnapshotVersion,
                    supportsAtomicRequests = infoResult.info.supportsAtomicRequests,
                    atomicCapabilities = if (infoResult.info.supportsAtomicRequests)
                        requireNotNull(infoResult.info.atomicCapabilities) else null,
                    transactionCapabilities = infoResult.info.transactionCapabilities,
                    restoreCapabilities = infoResult.info.atomicCapabilities.takeIf {
                        infoResult.info.supportsVersionedRestore && infoResult.stateSchema != null
                    },
                    supportsStateBackup = infoResult.info.supportsStateBackup,
                    supportsHistoryAllocations = infoResult.info.supportsHistoryAllocations,
                    supportsHistoryBackupCoverage = infoResult.info.supportsHistoryBackupCoverage,
                    supportsRestoreTargetAbsence = infoResult.info.supportsRestoreTargetAbsence,
                    supportsRestoreTargetCreation = infoResult.info.supportsRestoreTargetCreation,
                    supportsRestoreTargetEmptiness = infoResult.info.supportsRestoreTargetEmptiness,
                    supportsRetainedDeletedLifetimes = infoResult.info.supportsRetainedDeletedLifetimes,
                    supportsMapValueGraphs = infoResult.info.supportsMapValueGraphs,
                    supportsScanPages = infoResult.info.supportsScanPages,
                    supportsRowStream = infoResult.supportsRowStream,
                )
            } catch (error: Throwable) {
                if (ownsClient) {
                    try {
                        client.close()
                    } catch (cleanupError: Throwable) {
                        cleanupError.rethrowIfFatal()
                    }
                }
                try {
                    tunnel?.close()
                } catch (cleanupError: Throwable) {
                    cleanupError.rethrowIfFatal()
                }
                throw error
            }
        }

        private fun validateSshConfig(config: RemoteSshConfig) {
            if (config.host.isBlank()) {
                throw IllegalArgumentException("SSH host cannot be blank.")
            }
            if (config.port !in 1..65535) {
                throw IllegalArgumentException("SSH port must be between 1 and 65535.")
            }
            if (config.localPort != null && config.localPort !in 1..65535) {
                throw IllegalArgumentException("SSH local port must be between 1 and 65535.")
            }
            if (config.remotePort != null && config.remotePort !in 1..65535) {
                throw IllegalArgumentException("SSH remote port must be between 1 and 65535.")
            }
            if (config.user != null && config.user.isBlank()) {
                throw IllegalArgumentException("SSH user cannot be blank.")
            }
            if (config.remoteHost != null && config.remoteHost.isBlank()) {
                throw IllegalArgumentException("SSH remote host cannot be blank.")
            }
            if (config.identityFile != null && config.identityFile.isBlank()) {
                throw IllegalArgumentException("SSH identity file cannot be blank.")
            }
            if (config.extraArgs.any { it.isBlank() }) {
                throw IllegalArgumentException("SSH extra arguments cannot contain blank values.")
            }
        }

        private fun resolveSshTarget(baseUrl: Url, config: RemoteSshConfig): SshTarget {
            val host = config.remoteHost ?: baseUrl.host
            val port = config.remotePort ?: baseUrl.port
            if (host.isBlank()) {
                throw IllegalArgumentException("SSH target host cannot be blank.")
            }
            if (port !in 1..65535) {
                throw IllegalArgumentException("SSH target port must be between 1 and 65535.")
            }
            return SshTarget(host = host, port = port)
        }

        private suspend fun fetchInfo(
            client: HttpClient,
            baseUrl: Url,
            bearerToken: String?,
            requestReadCapabilities: Boolean = true,
        ): InfoResult =
            executeNonFlowRequest(NON_FLOW_REQUEST_TIMEOUT_MILLIS, request = {
                client.prepareGet(buildUrl(baseUrl, RemoteStoreProtocol.infoPath)) {
                    headers {
                        append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                        if (requestReadCapabilities) {
                            append(RemoteStoreProtocol.infoVersionHeader, RemoteStoreProtocol.readCapabilitiesInfoVersion)
                        }
                        appendStoreHeaders(bearerToken)
                    }
                }
            }) { statement ->
                statement.execute { response ->
                    requireSuccess(response, "info")
                    requireContentType(response, RemoteStoreProtocol.contentType, "info")
                    val bytes = readResponseBytes(response, "info", MAX_FRAME_SIZE_BYTES)
                    check(bytes.isNotEmpty()) { "Remote store info returned an empty payload" }
                    val definitionsContext = DefinitionsConversionContext()
                    val info = RemoteStoreCodec.decode(RemoteStoreInfo.Serializer, bytes, definitionsContext)
                    InfoResult(info, definitionsContext, response.headers[RemoteStoreProtocol.stateSchemaHeader], bytes,
                        response.headers[RemoteStoreProtocol.transactionReceiptStoreHeader],
                        response.headers[RemoteStoreProtocol.scanRowsHeader] == "1" && response.headers[RemoteStoreProtocol.stateSchemaHeader] != null)
                }
            }

        private fun buildModelMap(
            info: RemoteStoreInfo,
            definitionsContext: ContainsDefinitionsContext,
        ): Map<UInt, IsRootDataModel> {
            val duplicateIds = info.modelIds.groupBy { it.id }.filterValues { it.size > 1 }.keys
            if (duplicateIds.isNotEmpty()) {
                throw IllegalStateException("Duplicate model id(s) in remote info: ${duplicateIds.joinToString(", ")}")
            }
            val duplicateNames = info.modelIds.groupBy { it.name }.filterValues { it.size > 1 }.keys
            if (duplicateNames.isNotEmpty()) {
                throw IllegalStateException("Duplicate model name(s) in remote info: ${duplicateNames.joinToString(", ")}")
            }
            val dataModels = definitionsContext.dataModels
            return buildMap {
                for (entry in info.modelIds) {
                    check(entry.id != 0u && entry.name.isPersistableModelName()) { "Invalid model identity in remote info" }
                    val reference = dataModels[entry.name]
                        ?: throw IllegalStateException("Model ${entry.name} missing from definitions")
                    val model = reference.get() as? IsRootDataModel
                        ?: throw IllegalStateException("Model ${entry.name} is not a root data model")
                    check(model.Meta.name == entry.name) { "Remote definition does not match model name" }
                    put(entry.id, model)
                }
            }
        }

        private fun buildUrl(baseUrl: Url, path: String): Url =
            Url(baseUrl.toString().substringBefore('?').substringBefore('#').trimEnd('/') + path)

        private fun validateBaseUrl(baseUrl: Url) {
            if (baseUrl.host.isBlank()) {
                throw IllegalArgumentException("Remote store base URL requires a host.")
            }
            if (baseUrl.parameters.names().isNotEmpty()) {
                throw IllegalArgumentException("Remote store base URL cannot contain query parameters.")
            }
            if (baseUrl.fragment.isNotEmpty()) {
                throw IllegalArgumentException("Remote store base URL cannot contain a fragment.")
            }
            if (!baseUrl.user.isNullOrEmpty() || !baseUrl.password.isNullOrEmpty()) {
                throw IllegalArgumentException("Remote store base URL cannot contain user info.")
            }
        }

        internal fun collectDefinitions(models: Collection<IsRootDataModel>): Definitions {
            val dataModels = mutableMapOf<String, MarykPrimitive>()
            val enums = mutableMapOf<String, MarykPrimitive>()
            val typeEnums = mutableMapOf<String, MarykPrimitive>()
            val definitions = mutableListOf<MarykPrimitive>()

            fun append(primitive: MarykPrimitive) {
                val registry = when (primitive.Meta.primitiveType) {
                    PrimitiveType.EnumDefinition -> enums
                    PrimitiveType.TypeDefinition -> typeEnums
                    else -> dataModels
                }
                val name = primitive.Meta.name
                val existing = registry[name]
                if (existing == null) {
                    registry[name] = primitive
                    definitions.add(primitive)
                } else if (existing !== primitive) {
                    fun encode(definition: MarykPrimitive) = RemoteStoreCodec.encode(
                        Definitions.Serializer, Definitions(definition), DefinitionsConversionContext(), MAX_FRAME_SIZE_BYTES,
                    )
                    require(encode(existing).contentEquals(encode(primitive))) {
                        "Conflicting remote definitions named `$name`"
                    }
                }
            }

            for (model in models.sortedBy { it.Meta.name }) {
                val dependencies = mutableListOf<MarykPrimitive>()
                model.getAllDependencies(dependencies)
                dependencies.forEach(::append)
                append(model as MarykPrimitive)
            }
            return Definitions(definitions)
        }
    }

    override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
        if (transactionCapabilities == null) return TransactionResponse(TransactionStatus.Unsupported)
        return try {
            executeBatchDirect(Requests(request), commitReplay = isTransactionCommitReplay(request)).single() as TransactionResponse
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            TransactionResponse(if (request.commit) TransactionStatus.OutcomeUnknown else TransactionStatus.Aborted, message = error.message)
        }
    }

    override suspend fun executeAtomic(request: AtomicRequest): AtomicResponse {
        currentTransaction(this)?.let { return it.executeAtomic(request) }
        if (!supportsAtomicRequests) return AtomicResponse(AtomicStatus.Unsupported)
        try { validateAtomicCounts(request, requireNotNull(atomicCapabilities)) } catch (abort: AtomicAbort) { return abort.response }
        return try {
            execute(Requests(request)).single() as AtomicResponse
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            AtomicResponse(AtomicStatus.OutcomeUnknown, message = error.message)
        }
    }

    override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
        request: RQ,
    ): RP {
        currentTransaction(this)?.let { return it.execute(request).response }
        val transportable = request as? IsTransportableRequest<*>
            ?: throw IllegalArgumentException("Request ${request::class.simpleName} is not transportable")
        val responses = execute(Requests(transportable))
        @Suppress("UNCHECKED_CAST")
        return responses.single() as RP
    }

    override fun <DM : IsRootDataModel> streamRows(request: ScanRequest<DM>): Flow<ValuesWithMetaData<DM>>? {
        if (!supportsRowStream) return null
        // Ktor may run its streaming callback on the engine dispatcher. Hand off one page at a time.
        return channelFlow<List<ValuesWithMetaData<DM>>> {
            check(currentTransaction(this@RemoteDataStore) == null) { "Row streams cannot join a transaction" }
            requireOpen()
            val descriptor = batchRequestDescriptor(request)
            val payload = RemoteStoreCodec.encode(
                Requests.Serializer, Requests(request), requestContext(request.dataModel, descriptor.models), MAX_REQUEST_BODY_BYTES,
            )
            registerLocalDataModels(descriptor.models)
            streamingRequests.run {
                withReadSchemaRetry(readOnly = true) { schema ->
                    httpClient.preparePost(buildUrl(baseUrl, RemoteStoreProtocol.scanRowsPath)) {
                        headers {
                            appendTypedRequestHeaders(schema)
                            appendStoreHeaders(bearerToken)
                            append(HttpHeaders.Accept, RemoteStoreProtocol.streamContentType)
                        }
                        setBody(payload)
                    }.execute { response ->
                        requireSuccess(response, "scan rows")
                        verifyResponseSchema(response, schema)
                        requireContentType(response, RemoteStoreProtocol.streamContentType, "scan rows")
                        val channel = response.bodyAsChannel()
                        val prefix = ByteArray(Int.SIZE_BYTES)
                        val progress = ScanPageProgress(request)
                        try {
                            do {
                                val frame = withTimeout(NON_FLOW_REQUEST_TIMEOUT_MILLIS) {
                                    val length = checkNotNull(readFrameLength(channel, prefix)) { "Incomplete scan stream" }.length
                                    check(length in 1..MAX_FRAME_SIZE_BYTES) { "Invalid scan frame length: $length" }
                                    ByteArray(length).also { readFramePayload(channel, it) }
                                }
                                @Suppress("UNCHECKED_CAST")
                                val page = decodeResponse(frame, descriptor) as ValuesResponse<DM>
                                val next = progress.advance(page)
                                send(page.values)
                            } while (next != null)
                            withTimeout(NON_FLOW_REQUEST_TIMEOUT_MILLIS) {
                                check(readFrameLength(channel, prefix) == null) { "Trailing scan frames" }
                            }
                        } catch (error: Throwable) {
                            RemoteFlowHandle(response, channel).close()
                            throw error
                        }
                    }
                }
            }
        }.buffer(0).transform { rows -> for (row in rows) emit(row) }
    }

    override suspend fun <DM : IsRootDataModel> executeScanPage(
        request: ScanRequest<DM>, capture: ScanPageCapture,
    ): ValuesResponse<DM> {
        if (!supportsScanPages) throw RequestException("Remote store does not support scan prefixes")
        if (currentTransaction(this) != null) throw RequestException("Scan prefixes cannot join a transaction")
        if (request.aggregations != null) throw RequestException("Scan prefixes cannot include aggregations")
        @Suppress("UNCHECKED_CAST")
        return executeBatchDirect(Requests(request), scanCapture = capture).single() as ValuesResponse<DM>
    }

    override suspend fun <DM : IsRootDataModel> executeScans(requests: List<ScanRequest<DM>>): List<ValuesResponse<DM>> {
        if (requests.isEmpty()) return emptyList()
        // The batch decoder checks each response against the corresponding request descriptor.
        @Suppress("UNCHECKED_CAST")
        return execute(Requests(requests)) as List<ValuesResponse<DM>>
    }

    /** Execute an ordered request batch in one remote round trip. */
    suspend fun execute(requests: Requests): List<IsResponse> {
        currentTransaction(this)?.let { transaction ->
            val members = requests.requests.map { member ->
                member as? IsStoreRequest<*, *>
                    ?: throw IllegalArgumentException("This request cannot join a transaction")
            }
            return transaction.executeBatch(members).responses
        }
        return executeBatchDirect(requests)
    }

    private suspend fun executeBatchDirect(
        requests: Requests, commitReplay: Boolean = false, scanCapture: ScanPageCapture? = null,
    ): List<IsResponse> {
        requireOpen()
        val submitted = Requests(requests.requests.toList())
        require(submitted.requests.isNotEmpty()) { "Remote execute request list cannot be empty" }
        val descriptors = submitted.requests.map(::batchRequestDescriptor)

        val context = requestContext(descriptors.first().dataModel, descriptors.flatMap { it.models })
        val payload = RemoteStoreCodec.encode(Requests.Serializer, submitted, context, MAX_REQUEST_BODY_BYTES)
        val readOnly = submitted.requests.all {
            it is IsFetchRequest<*, *> || it is CollectRequest<*, *> && it.request is IsFetchRequest<*, *>
        }
        val bytePages = (submitted.requests.singleOrNull() as? ScanRequest<*>)?.byteLimitedPages == true
        return executeEncodedBatch(payload, descriptors, readOnly, commitReplay, scanCapture, bytePages)
    }

    private suspend fun executeEncodedBatch(
        payload: ByteArray,
        descriptors: List<BatchRequestDescriptor>,
        readOnly: Boolean = false,
        commitReplay: Boolean = false,
        scanCapture: ScanPageCapture? = null,
        bytePages: Boolean = false,
    ): List<IsResponse> {
        val models = descriptors.flatMap { it.models }
        // Composite responses recover generated operands from the exact bytes sent on the wire.
        val responseDescriptors = if (descriptors.any { it.atomicRequest != null || it.transactionRequest != null }) {
            val values = RemoteStoreCodec.decodeValues(Requests.Serializer, payload, requestContext(descriptors.first().dataModel, models))
            @Suppress("UNCHECKED_CAST")
            val members = values.original(Requests.requests.index) as List<TypedValue<RequestType, Any>>
            descriptors.mapIndexed { index, descriptor ->
                if (descriptor.atomicRequest == null && descriptor.transactionRequest == null) descriptor
                else members[index].let { batchRequestDescriptor(it.type, it.value) }
            }
        } else descriptors
        registerLocalDataModels(models)
        suspend fun executeRequest(path: String, schema: String?): List<IsResponse> =
            executeNonFlowRequest(request = {
                httpClient.preparePost(buildUrl(baseUrl, path)) {
                    headers {
                        appendTypedRequestHeaders(schema)
                        if (bytePages) append(RemoteStoreProtocol.bytePagesHeader, "1")
                        scanCapture?.let { append(RemoteStoreProtocol.scanPageHeader, it.maxBytes.toString()) }
                        if (path == RemoteStoreProtocol.transactionReceiptPath) {
                            append(RemoteStoreProtocol.transactionReceiptStoreHeader, requireNotNull(transactionReceiptStoreId))
                            append(RemoteStoreProtocol.transactionReceiptOriginHeader, requireNotNull(stateSchema))
                        }
                        append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                        append(RemoteStoreProtocol.orderedViewHeader, RemoteStoreProtocol.sharedOrderedViewVersion)
                        append(
                            RemoteStoreProtocol.executeProtocolHeader,
                            RemoteStoreProtocol.batchExecuteProtocol,
                        )
                        appendStoreHeaders(bearerToken)
                    }
                    setBody(payload)
                }
            }) { statement ->
                statement.execute { response ->
                    requireSuccess(response, "execute")
                    verifyResponseSchema(response, schema)
                    requireContentType(response, RemoteStoreProtocol.contentType, "execute")
                    if (responseDescriptors.size > 1) {
                        val length = validateResponseLength(response, "execute", MAX_BATCH_RESPONSE_BODY_BYTES)
                        if (length != null && length <= RemoteStoreProtocol.smallBatchResponseBytes) {
                            val bytes = readResponseBytes(response, "execute", RemoteStoreProtocol.smallBatchResponseBytes)
                            decodeFramedBatchResponse(bytes, responseDescriptors)
                        } else {
                            readExecuteFrames(response.bodyAsChannel(), responseDescriptors.size) { frame, index ->
                                decodeResponse(frame, responseDescriptors[index])
                            }
                        }
                    } else {
                        val bytes = readResponseBytes(response, "execute", MAX_BATCH_RESPONSE_BODY_BYTES)
                        if (scanCapture == null) decodeSingleExecuteResponse(bytes, responseDescriptors)
                        else {
                            check(response.headers[RemoteStoreProtocol.scanPageHeader] == "1") { "Missing scan page metadata" }
                            val prefix = checkNotNull(RemoteStoreCodec.readLengthPrefix(bytes, 0))
                            check(prefix.length in 1..minOf(MAX_FRAME_SIZE_BYTES, bytes.size - prefix.nextOffset))
                            val end = prefix.nextOffset + prefix.length
                            val page = decodeResponse(bytes, responseDescriptors.single(), prefix.nextOffset, prefix.length)
                            scanCapture.readFrom(bytes, end, page as ValuesResponse<*>)
                            listOf(page)
                        }
                    }
                }
            }

        if (!commitReplay) {
            return withReadSchemaRetry(readOnly) { executeRequest(RemoteStoreProtocol.executePath, it) }
        }
        // Only the original binding can execute a journal. A compatible new
        // binding might point to another store or an older recovery point.
        if (stateSchema != null && stateSchema == readSchema.value) {
            try {
                return executeRequest(RemoteStoreProtocol.executePath, stateSchema)
            } catch (error: RemoteHttpStatusException) {
                if (!refreshReadSchema(error, stateSchema)) throw error
            } catch (_: IOException) {
                // A stale connection can fail before the replacement rejects the old binding.
                // Only a receipt lookup is safe after this ambiguous response.
            }
        }
        if (stateSchema == null || transactionReceiptStoreId == null) return listOf(transactionReceiptUnavailable())
        return withReadSchemaRetry(readOnly = true) { executeRequest(RemoteStoreProtocol.transactionReceiptPath, it) }
    }

    private fun decodeSingleExecuteResponse(
        responseBytes: ByteArray,
        descriptors: List<BatchRequestDescriptor>,
    ): List<IsResponse> {
        if (responseBytes.isEmpty()) {
            throw IllegalStateException("Remote store execute returned an empty payload")
        }

        return try {
            decodeFramedBatchResponse(responseBytes, descriptors)
        } catch (framingError: IllegalStateException) {
            if (descriptors.size != 1 || responseBytes.size > MAX_FRAME_SIZE_BYTES) {
                throw framingError
            }
            try {
                listOf(decodeResponse(responseBytes, descriptors.single()))
            } catch (_: IllegalStateException) {
                throw framingError
            }
        }
    }

    private fun decodeFramedBatchResponse(
        responseBytes: ByteArray,
        descriptors: List<BatchRequestDescriptor>,
    ): List<IsResponse> {
        val responses = ArrayList<IsResponse>(descriptors.size)
        var offset = 0
        descriptors.forEachIndexed { index, descriptor ->
            val lengthResult = RemoteStoreCodec.readLengthPrefix(responseBytes, offset)
                ?: throw IllegalStateException("Missing response length prefix for batch item $index")
            if (lengthResult.length < 0) {
                throw IllegalStateException("Invalid response length prefix: ${lengthResult.length}")
            }
            if (lengthResult.length == 0) {
                throw IllegalStateException("Invalid response length prefix: 0")
            }
            if (lengthResult.length > MAX_FRAME_SIZE_BYTES) {
                throw IllegalStateException(
                    "Response frame exceeds max size: ${lengthResult.length} > $MAX_FRAME_SIZE_BYTES"
                )
            }
            val endIndex = lengthResult.nextOffset + lengthResult.length
            if (endIndex > responseBytes.size) {
                throw IllegalStateException("Response payload truncated for batch item $index")
            }
            responses += decodeResponse(
                responseBytes,
                descriptor,
                offset = lengthResult.nextOffset,
                length = lengthResult.length,
            )
            offset = endIndex
        }
        if (offset != responseBytes.size) {
            throw IllegalStateException("Response contains trailing bytes after payload")
        }
        return responses
    }

    private fun decodeResponse(
        payload: ByteArray,
        descriptor: BatchRequestDescriptor,
        offset: Int = 0,
        length: Int = payload.size - offset,
    ): IsResponse {
        val responseContext = requestContext(descriptor.dataModel, descriptor.models)
        @Suppress("UNCHECKED_CAST")
        return RemoteStoreCodec.decode(
            descriptor.responseModel.Serializer,
            payload,
            responseContext,
            offset,
            length,
        ).let { response ->
            when {
                response is AddResponse<*> -> response.also {
                    descriptor.addExpectation?.let { expected ->
                        it.requireMatchingAddAcknowledgements(descriptor.dataModel.Meta.name, expected.count, expected.keys)
                    }
                }
                response is TransactionResponse && descriptor.transactionRequest != null -> restoreTransactionGeneratedValues(response, descriptor.transactionRequest)
                response is AtomicResponse && descriptor.atomicRequest != null -> restoreAtomicGeneratedValues(response, descriptor.atomicRequest)
                response is AtomicResponse && response.status == AtomicStatus.Committed -> response.also {
                    descriptor.commitShape?.validate(it.responses)
                }
                response is TransactionResponse && response.status == TransactionStatus.Committed -> response.also {
                    descriptor.commitShape?.validate(it.responses)
                }
                else -> response as IsResponse
            }
        }
    }

    /** Execute an ordered request batch containing unresolved Inject values. */
    suspend fun execute(requests: ObjectValues<Requests, Requests.Companion>): List<IsResponse> {
        check(currentTransaction(this) == null) { "Unresolved Inject batches are not transaction operations" }
        requireOpen()
        @Suppress("UNCHECKED_CAST")
        val typedRequests = requests.original(Requests.requests.index)
            as? List<TypedValue<RequestType, Any>>
            ?: throw IllegalArgumentException("Remote execute request list cannot be empty")
        require(typedRequests.isNotEmpty()) { "Remote execute request list cannot be empty" }
        val descriptors = typedRequests.map { typed ->
            batchRequestDescriptor(typed.type, typed.value)
        }
        val context = requestContext(descriptors.first().dataModel, descriptors.flatMap { it.models })
        val payload = RemoteStoreCodec.encodeValues(
            Requests.Serializer,
            requests,
            context,
            MAX_REQUEST_BODY_BYTES,
        )
        return executeEncodedBatch(payload, descriptors)
    }

    private fun batchRequestDescriptor(request: IsTransportableRequest<*>): BatchRequestDescriptor {
        val executableRequest = if (request is CollectRequest<*, *>) request.request else request
        if (!supportsMapValueGraphs) {
            val members = if (executableRequest is TransactionRequest) executableRequest.requests else listOf(executableRequest)
            if (members.any { it is IsFetchRequest<*, *> && it.select?.selectsEachMapValue() == true }) {
                throw RequestException("Remote store does not support eachValueGraph")
            }
        }
        if (executableRequest is TransactionRequest) {
            val models = (executableRequest.requests + executableRequest.initialGuards).map { it.dataModel }
                .ifEmpty { dataModelsById.values.firstOrNull()?.let(::listOf) ?: listOf(EmptyRemoteTransactionAnchor) }
            val shape = CommittedResponseShape(executableRequest.requests)
            @Suppress("UNCHECKED_CAST")
            return BatchRequestDescriptor(TransactionResponse as IsTypedObjectDataModel<in IsResponse, *, RequestContext, RequestContext>,
                models.first(), models, commitShape = shape, transactionRequest = executableRequest.takeIf { shape.needsGeneratedValues })
        }
        if (executableRequest is AtomicRequest) {
            val models = (executableRequest.requests + executableRequest.guards).map { it.dataModel }
            val shape = CommittedResponseShape(executableRequest.requests)
            @Suppress("UNCHECKED_CAST")
            return BatchRequestDescriptor(AtomicResponse as IsTypedObjectDataModel<in IsResponse, *, RequestContext, RequestContext>,
                models.first(), models, commitShape = shape, atomicRequest = executableRequest.takeIf { shape.needsGeneratedValues })
        }
        val storeRequest = executableRequest as? IsStoreRequest<*, *>
            ?: throw IllegalArgumentException(
                "Remote execute only accepts store requests or CollectRequest wrappers"
            )
        @Suppress("UNCHECKED_CAST")
        return BatchRequestDescriptor(
            executableRequest.responseModel as IsTypedObjectDataModel<in IsResponse, *, RequestContext, RequestContext>,
            storeRequest.dataModel,
            addExpectation = (storeRequest as? AddRequest<*>)?.let { AddExpectation(it.objects.size, it.keysForObjects?.toList()) },
        )
    }

    private fun batchRequestDescriptor(type: RequestType, value: Any): BatchRequestDescriptor {
        if (value is IsTransportableRequest<*>) {
            return batchRequestDescriptor(value)
        }
        val values = value as? ObjectValues<*, *>
            ?: throw IllegalArgumentException("Unsupported remote batch request value ${value::class.simpleName}")
        if (type == RequestType.Collect || type == RequestType.Atomic || type == RequestType.Transaction) {
            val collectRequest = values.toDataObject() as? IsTransportableRequest<*>
                ?: throw IllegalArgumentException("Invalid CollectRequest in remote batch")
            return batchRequestDescriptor(collectRequest)
        }
        if (!supportsMapValueGraphs && (type == RequestType.Get || type == RequestType.Scan)) {
            val selection = when (val graph = values.original(3u)) {
                is ObjectValues<*, *> -> graph.toDataObject()
                else -> graph
            }
            if (selection is IsPropRefGraph<*> && selection.selectsEachMapValue()) {
                throw RequestException("Remote store does not support eachValueGraph")
            }
        }
        val dataModel = when (val captured = values.original(1u)) {
            is IsRootDataModel -> captured
            is IsDataModelReference<*> -> captured.get() as? IsRootDataModel
            else -> null
        } ?: throw IllegalArgumentException("Remote batch request ${type.name} has no root data model")

        @Suppress("UNCHECKED_CAST")
        val responseModel = when (type) {
            RequestType.Add -> AddResponse
            RequestType.Change -> ChangeResponse
            RequestType.Delete -> DeleteResponse
            RequestType.Get, RequestType.Scan -> ValuesResponse
            RequestType.GetChanges, RequestType.ScanChanges -> ChangesResponse
            RequestType.GetUpdates, RequestType.ScanUpdates, RequestType.ScanUpdateHistory, RequestType.GetUpdateHistory -> UpdatesResponse
            RequestType.Collect, RequestType.Atomic -> error("Composite request handled above")
        } as IsTypedObjectDataModel<in IsResponse, *, RequestContext, RequestContext>

        val addExpectation = if (type == RequestType.Add) values.addExpectation() else null
        return BatchRequestDescriptor(responseModel, dataModel, addExpectation = addExpectation)
    }

    private fun ObjectValues<*, *>.addExpectation(): AddExpectation? {
        val count = (original(AddRequest.objects.index) as? List<*>)?.size ?: return null
        val keys = (original(AddRequest.keysForObjects.index) as? List<*>)?.map {
            it as? Key<*> ?: return AddExpectation(count, null)
        }
        return AddExpectation(count, keys)
    }

    override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
        request: RQ,
    ): Flow<IsUpdateResponse<DM>> {
        check(currentTransaction(this) == null) { "Subscriptions are not transaction operations" }
        if (request.select?.selectsEachMapValue() == true) {
            throw RequestException("eachValueGraph is only supported for finite Get and Scan")
        }
        val retryEnabled = flowRetryPolicy.maxReconnectAttempts > 0u
        val reconnectableScan = if (retryEnabled) (request as? ScanUpdatesRequest<*>)?.copyWithOwnedQuery() else null
        val transportable = (reconnectableScan ?: request) as? IsTransportableRequest<*>
            ?: throw IllegalArgumentException("Request ${request::class.simpleName} is not transportable")
        val context = requestContext(request.dataModel)
        val payload = RemoteStoreCodec.encode(Requests.Serializer, Requests(transportable), context, MAX_REQUEST_BODY_BYTES)
        val retriesPointOpening = request is GetUpdatesRequest<*> && retryEnabled
        val requiresScanRebuildSupport = reconnectableScan != null && reconnectableScan.orderedKeys == null
        val scanRetryPayload = reconnectableScan?.run {
            val rebuild = dataModel.scanUpdates(
                startKey = startKey, where = where, order = order, limit = limit, includeStart = includeStart,
                fromVersion = fromVersion, toVersion = toVersion, maxVersions = maxVersions,
                select = select, filterSoftDeleted = filterSoftDeleted, orderedKeys = emptyList(),
            )
            RemoteStoreCodec.encode(
                Requests.Serializer, Requests(rebuild), requestContext(dataModel), MAX_REQUEST_BODY_BYTES,
            )
        }

        registerLocalDataModels(listOf(request.dataModel))

        return callbackFlow {
            requireOpen()
            val job = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                val useFlowProtocolV2 = flowRetryPolicy.maxReconnectAttempts > 0u ||
                    flowRetryPolicy.heartbeatTimeoutMillis != null
                var reconnectAttempts = 0u
                var reconnectDelayMillis = flowRetryPolicy.initialDelayMillis
                var openingCheckpoint: QueryCheckpoint? = null
                var openingSupportsGapFrame = false
                while (true) {
                    val schema = readSchema.value
                    try {
                        if (reconnectAttempts > 0u) reopenInactiveSshTunnel()
                        var receivedFrame = false
                        var rebuild = if (retriesPointOpening) {
                            OrderedReconnect<DM>(openingCheckpoint ?: QueryCheckpoint(0uL), OrderedOpeningMode.Point)
                        } else {
                            openingCheckpoint?.let { OrderedReconnect<DM>(it, OrderedOpeningMode.Scan) }
                        }
                        val statement = httpClient.preparePost(buildUrl(baseUrl, RemoteStoreProtocol.flowPath)) {
                            headers {
                                appendTypedRequestHeaders(schema)
                                append(HttpHeaders.Accept, RemoteStoreProtocol.streamContentType)
                                append(RemoteStoreProtocol.flowGapHeader, RemoteStoreProtocol.flowGapVersion)
                                appendStoreHeaders(bearerToken)
                                if (useFlowProtocolV2) {
                                    append(
                                        RemoteStoreProtocol.flowProtocolHeader,
                                        RemoteStoreProtocol.resumableFlowProtocol,
                                    )
                                }
                            }
                            setBody(if (rebuild != null && scanRetryPayload != null) scanRetryPayload else payload)
                        }
                        suspend fun deliver(update: IsUpdateResponse<DM>) {
                            try {
                                // Fail within a bounded interval when the collector stops accepting updates.
                                withTimeout(1_000) { send(update) }
                            } catch (error: TimeoutCancellationException) {
                                if (!currentCoroutineContext().isActive) throw error
                                throw RemoteFlowBackpressureException(
                                    "Remote store flow terminated because collector backpressure prevented update delivery"
                                )
                            }
                        }
                        suspend fun processResponse(response: HttpResponse) {
                            requireSuccess(response, "flow")
                            verifyResponseSchema(response, schema)
                            requireContentType(response, RemoteStoreProtocol.streamContentType, "flow")
                            val supportsGapFrame = response.headers[RemoteStoreProtocol.flowGapHeader] ==
                                RemoteStoreProtocol.flowGapVersion
                            // Peers from before gap negotiation can send chronological rows instead of a complete opening.
                            if (rebuild != null && !supportsGapFrame &&
                                (requiresScanRebuildSupport || !orderedScanStart(reconnectableScan, payload).canResume(false))
                            ) {
                                throw UpdateStreamGapException("Remote store cannot rebuild the interrupted scan. Open a fresh subscription.")
                            }
                            val channel = response.bodyAsChannel()
                            val handle = RemoteFlowHandle(response, channel)
                            listeners.add(handle)

                            try {
                                val lengthBuffer = ByteArray(4)
                                while (!channel.isClosedForRead) {
                                    val lengthResult = try {
                                        val heartbeatTimeoutMillis = flowRetryPolicy.heartbeatTimeoutMillis
                                        if (heartbeatTimeoutMillis == null) {
                                            readFrameLength(channel, lengthBuffer)
                                        } else {
                                            withTimeout(heartbeatTimeoutMillis) {
                                                readFrameLength(channel, lengthBuffer)
                                            }
                                        }
                                    } catch (error: TimeoutCancellationException) {
                                        if (!currentCoroutineContext().isActive) {
                                            throw error
                                        }
                                        throw RemoteFlowDisconnectedException(
                                            "Remote store flow heartbeat timed out"
                                        )
                                    } ?: break
                                    if (supportsGapFrame && lengthResult.length == RemoteStoreProtocol.flowGapLength) {
                                        throw UpdateStreamGapException()
                                    }
                                    if (lengthResult.length < 0) {
                                        throw IllegalStateException("Invalid streamed response length prefix: ${lengthResult.length}")
                                    }
                                    if (lengthResult.length == 0) {
                                        if (useFlowProtocolV2) {
                                            continue
                                        }
                                        throw IllegalStateException("Invalid streamed response length prefix: 0")
                                    }
                                    if (lengthResult.length > MAX_FRAME_SIZE_BYTES) {
                                        throw IllegalStateException("Streamed response frame exceeds max size: ${lengthResult.length} > $MAX_FRAME_SIZE_BYTES")
                                    }
                                    val messageBytes = ByteArray(lengthResult.length)
                                    try {
                                        val heartbeatTimeoutMillis = flowRetryPolicy.heartbeatTimeoutMillis
                                        if (heartbeatTimeoutMillis == null) {
                                            readFramePayload(channel, messageBytes)
                                        } else {
                                            withTimeout(heartbeatTimeoutMillis) {
                                                readFramePayload(channel, messageBytes)
                                            }
                                        }
                                    } catch (error: TimeoutCancellationException) {
                                        if (!currentCoroutineContext().isActive) {
                                            throw error
                                        }
                                        throw RemoteFlowDisconnectedException(
                                            "Remote store flow frame payload timed out"
                                        )
                                    }
                                    val responseContext = requestContext(request.dataModel)
                                    val updatesResponse = RemoteStoreCodec.decode(UpdatesResponse.Serializer, messageBytes, responseContext)
                                    if (updatesResponse.updates.isEmpty()) {
                                        throw IllegalStateException("Remote store flow returned empty update frame")
                                    }
                                    if (updatesResponse.dataModel.Meta.name != request.dataModel.Meta.name) {
                                        throw IllegalStateException(
                                            "Remote store flow data model mismatch: expected `${request.dataModel.Meta.name}` but got `${updatesResponse.dataModel.Meta.name}`"
                                        )
                                    }
                                    for (decodedUpdate in updatesResponse.updates) {
                                        @Suppress("UNCHECKED_CAST")
                                        val update = decodedUpdate as IsUpdateResponse<DM>
                                        val opening = rebuild
                                        if (opening != null && !opening.complete) {
                                            val step = opening.accept(update)
                                            for (event in step.events) deliver(event)
                                            rebuild = step.state
                                        } else {
                                            deliver(update)
                                        }
                                        if (!receivedFrame && (scanRetryPayload != null || retriesPointOpening) && update is OrderedKeysUpdate) {
                                            if (openingCheckpoint == null) openingSupportsGapFrame = supportsGapFrame
                                            openingCheckpoint = (openingCheckpoint ?: QueryCheckpoint(0uL))
                                                .advanceTo(QueryCheckpoint(update.version))
                                        }
                                        receivedFrame = true
                                        if (rebuild?.complete != false) {
                                            reconnectAttempts = 0u
                                            reconnectDelayMillis = flowRetryPolicy.initialDelayMillis
                                        }
                                    }
                                }
                            } finally {
                                handle.close()
                                listeners.remove(handle)
                            }
                        }
                        val heartbeatTimeoutMillis = flowRetryPolicy.heartbeatTimeoutMillis
                        if (heartbeatTimeoutMillis == null) {
                            statement.execute(::processResponse)
                        } else {
                            supervisorScope {
                                val headersReceived = CompletableDeferred<Unit>()
                                val flowExecution = async {
                                    statement.execute { response ->
                                        headersReceived.complete(Unit)
                                        processResponse(response)
                                    }
                                }
                                flowExecution.invokeOnCompletion { cause ->
                                    if (cause != null) {
                                        headersReceived.completeExceptionally(cause)
                                    }
                                }
                                try {
                                    try {
                                        withTimeout(heartbeatTimeoutMillis) {
                                            headersReceived.await()
                                        }
                                    } catch (_: TimeoutCancellationException) {
                                        flowExecution.cancel()
                                        throw RemoteFlowDisconnectedException(
                                            "Remote store flow timed out waiting for response headers"
                                        )
                                    }
                                    flowExecution.await()
                                } finally {
                                    flowExecution.cancel()
                                }
                            }
                        }
                        if (flowRetryPolicy.maxReconnectAttempts == 0u) {
                            return@launch
                        }
                        throw RemoteFlowDisconnectedException(
                            if (receivedFrame) {
                                "Remote store flow disconnected"
                            } else {
                                "Remote store flow ended before its first update"
                            }
                        )
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        error.rethrowIfFatal()
                        if (reconnectAttempts >= flowRetryPolicy.maxReconnectAttempts) throw error
                        if (!isRetryableRemoteFlowFailure(error) && !refreshReadSchema(error, schema)) throw error
                        if (openingCheckpoint != null && !orderedScanStart(reconnectableScan, payload).canResume(openingSupportsGapFrame)) {
                            throw UpdateStreamGapException(
                                "Remote store cannot preserve the interrupted scan's index start. Open a fresh subscription.",
                                error,
                            )
                        }
                        reconnectAttempts++
                        if (reconnectDelayMillis > 0) {
                            delay(reconnectDelayMillis)
                        }
                        reconnectDelayMillis = (
                            reconnectDelayMillis.toDouble() * flowRetryPolicy.backoffMultiplier
                        ).toLong().coerceAtMost(flowRetryPolicy.maxDelayMillis)
                    }
                }
            }
            listeners.track(job) { cause ->
                close(cause)
            }
            job.start()

            awaitClose {
                job.cancel()
            }
        // A reconnect can replay a three-update initial state before a newly scheduled collector runs.
        // Keep that minimal burst without allowing a slow collector to retain large update frames.
        }.buffer(3)
    }

    private suspend fun reopenInactiveSshTunnel() {
        sshTunnelMutex.withLock {
            val tunnel = sshTunnel ?: return
            val reopened = sshTunnelReconnect?.reopenIfInactive(tunnel) ?: tunnel
            if (reopened !== tunnel) updateSshSocketPath((reopened as SshUnixSocketTunnel).socketPath)
            sshTunnel = reopened
        }
    }

    override suspend fun writeStateBackup(writer: DataStoreStateBackupWriter, options: DataStoreStateBackupOptions): DataStoreStateBackupManifest {
        check(currentTransaction(this) == null) { "State backup is not a transaction operation" }
        requireOpen()
        if (!supportsStateBackup) throw RequestException("Remote store does not support state backup")
        val schema = stateSchema ?: throw RequestException("Remote server does not bind state backup to its schema")
        return streamingRequests.run {
            val captureId = Uuid.random().toString()
            try {
                val statement = httpClient.prepareGet(buildUrl(baseUrl, RemoteStoreProtocol.stateBackupPath)) {
                    url.parameters.append("captureId", captureId)
                    url.parameters.append("batchSize", options.batchSize.toString())
                    url.parameters.append("maxChunkBytes", options.maxChunkBytes.toString())
                    headers {
                        append(HttpHeaders.Accept, RemoteStoreProtocol.stateStreamContentType)
                        append(RemoteStoreProtocol.stateSchemaHeader, schema)
                        append(HttpHeaders.Connection, "close")
                        appendStoreHeaders(bearerToken)
                    }
                }
                receiveStateBackup(statement, schema, dataModelsById, writer)
            } catch (error: Throwable) {
                // A client engine can drain an abandoned response rather than close its socket.
                // Release the server-owned scope explicitly, independently of that connection.
                withContext(NonCancellable) {
                    try {
                        withTimeout(5_000) {
                            readNonFlowResponseBytes("state-backup cancellation") {
                                httpClient.preparePost(buildUrl(baseUrl, RemoteStoreProtocol.stateBackupCancelPath)) {
                                    url.parameters.append("captureId", captureId)
                                    headers { appendStoreHeaders(bearerToken) }
                                }
                            }
                        }
                    } catch (cleanupError: Throwable) {
                        if (cleanupError is Error) throw cleanupError
                        error.addSuppressed(cleanupError)
                    }
                }
                throw error
            }
        }
    }

    override suspend fun restoreStateVersion(model: IsRootDataModel, records: List<ValuesWithMetaData<IsRootDataModel>>, allocations: Map<Key<IsRootDataModel>, StateBackupAllocations>) {
        check(currentTransaction(this) == null) { "State restore is not a transaction operation" }
        requireOpen()
        if (!supportsStateBackup || keepAllVersions) throw RequestException("Remote state restore requires state support and history disabled")
        val schema = stateSchema ?: throw RequestException("Remote server does not bind state restore to its schema")
        val remoteModel = dataModelIdsByString[model.Meta.name]?.let(dataModelsById::get)
            ?: throw RequestException("Remote store does not define state restore model `${model.Meta.name}`")
        val payload = encodeStateRestoreBatch(remoteModel, DataStoreStateBackupChunk(model.Meta.name, records, allocations))
        streamingRequests.run {
            val response = readNonFlowResponseBytes("state-restore") {
                httpClient.preparePost(buildUrl(baseUrl, RemoteStoreProtocol.stateRestorePath)) {
                    headers {
                        append(HttpHeaders.ContentType, RemoteStoreProtocol.stateArchiveContentType)
                        append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                        append(RemoteStoreProtocol.stateSchemaHeader, schema)
                        appendStoreHeaders(bearerToken)
                    }
                    setBody(payload)
                }
            }
            if (!response.contentEquals(RemoteStoreProtocol.restoreVersionAcknowledgement)) throw RequestException("Remote state restore returned an invalid commit acknowledgement")
        }
    }

    override suspend fun verifyEmptyRestoreTarget(model: IsRootDataModel) {
        check(currentTransaction(this) == null) { "Restore is not a transaction operation" }
        requireOpen()
        if (!supportsRestoreTargetEmptiness) throw RequestException("Remote server cannot verify that the restore target is empty")
        verifyRestoreTarget(model, RemoteStoreProtocol.restoreTargetEmptyPath, STORE_COVERAGE_CHECK_TIMEOUT_MILLIS)
    }

    override suspend fun verifyRestoreTargetAbsence(model: IsRootDataModel, keys: List<Key<IsRootDataModel>>) {
        requireOpen()
        if (!supportsRestoreTargetAbsence) throw RequestException("Remote store does not support restore target verification")
        val payload = RestoreTargetKeysTransportCodec.encode(model, keys, MAX_REQUEST_BODY_BYTES)
        verifyRestoreTarget(model, RemoteStoreProtocol.restoreTargetAbsencePath, NON_FLOW_REQUEST_TIMEOUT_MILLIS, payload)
    }

    override suspend fun verifyRestoreTargetCreation(model: IsRootDataModel, creations: Map<Key<IsRootDataModel>, ULong>) {
        requireOpen()
        if (!supportsRestoreTargetCreation) throw RequestException("Remote store does not support restore creation verification")
        val payload = RestoreTargetCreationTransportCodec.encode(model, creations, MAX_REQUEST_BODY_BYTES)
        verifyRestoreTarget(model, RemoteStoreProtocol.restoreTargetAbsencePath, NON_FLOW_REQUEST_TIMEOUT_MILLIS,
            payload, RemoteStoreProtocol.restoreTargetCreationsContentType)
    }

    private suspend fun verifyRestoreTarget(
        model: IsRootDataModel, path: String, timeoutMillis: Long, payload: ByteArray? = null,
        contentType: String = RemoteStoreProtocol.restoreTargetKeysContentType,
    ) {
        val acknowledgement = RemoteStoreProtocol.restoreTargetVerificationAcknowledgement
        val response = streamingRequests.run {
            readNonFlowResponseBytes("restore target verification", maxBytes = acknowledgement.size, timeoutMillis = timeoutMillis,
                validateResponse = ::verifyTypedResponseSchema) {
                httpClient.preparePost(buildUrl(baseUrl, path)) {
                    url.parameters.append("model", model.Meta.name)
                    headers {
                        if (payload != null) append(HttpHeaders.ContentType, contentType)
                        appendSchemaBinding()
                        append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                        appendStoreHeaders(bearerToken)
                    }
                    if (payload != null) setBody(payload)
                }
            }
        }
        if (!response.contentEquals(acknowledgement)) throw RequestException("Remote store did not acknowledge restore target verification")
    }

    override suspend fun restoreVersion(request: RestoreVersionRequest) {
        check(currentTransaction(this) == null) { "Restore is not a transaction operation" }
        requireOpen()
        val capabilities = restoreCapabilities ?: throw RequestException("Remote store does not support atomic version-group restore")
        val schema = stateSchema ?: throw RequestException("Remote server does not bind versioned restore to its schema")
        validateRestoreVersion(request, capabilities)
        val models = request.updates.map { it.dataModel }
        val context = requestContext(request.dataModel, models).also {
            it.rejectUnknownProtoBufFields = true
        }
        val payload = RestoreVersionTransportCodec.encode(request, context, MAX_REQUEST_BODY_BYTES)
        registerLocalDataModels(models)
        val response = readNonFlowResponseBytes("restore-version") {
            httpClient.preparePost(buildUrl(baseUrl, RemoteStoreProtocol.restoreVersionPath)) {
                headers {
                    append(HttpHeaders.ContentType, RemoteStoreProtocol.schemaBoundUpdateContentType)
                    append(RemoteStoreProtocol.stateSchemaHeader, schema)
                    append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                    appendStoreHeaders(bearerToken)
                }
                setBody(payload)
            }
        }
        if (!response.contentEquals(RemoteStoreProtocol.restoreVersionAcknowledgement)) {
            throw RequestException("Remote restore returned an invalid commit acknowledgement")
        }
    }

    override suspend fun <DM : IsRootDataModel> processUpdate(
        updateResponse: UpdateResponse<DM>,
    ): ProcessResponse<DM> {
        check(currentTransaction(this) == null) { "Replication is not a transaction operation" }
        requireOpen()
        val schema = stateSchema ?: throw RequestException("Remote server does not bind replication to its schema")
        val context = requestContext(updateResponse.dataModel)
        val payload = RemoteStoreCodec.encode(UpdateResponse.Serializer, updateResponse, context, MAX_REQUEST_BODY_BYTES)
        registerLocalDataModels(listOf(updateResponse.dataModel))
        val responseBytes = readNonFlowResponseBytes("process-update") {
            httpClient.preparePost(buildUrl(baseUrl, RemoteStoreProtocol.processUpdatePath)) {
                headers {
                    append(HttpHeaders.ContentType, RemoteStoreProtocol.schemaBoundUpdateContentType)
                    append(RemoteStoreProtocol.stateSchemaHeader, schema)
                    append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                    appendStoreHeaders(bearerToken)
                }
                setBody(payload)
            }
        }
        if (responseBytes.isEmpty()) {
            throw IllegalStateException("Remote store process-update returned an empty payload")
        }

        val responseContext = requestContext(updateResponse.dataModel)
        val remoteResponse = RemoteStoreCodec.decode(RemoteProcessResponse.Serializer, responseBytes, responseContext)
        @Suppress("UNCHECKED_CAST")
        return ProcessResponse(remoteResponse.version, remoteResponse.result as IsDataModelResponse<DM>)
    }

    override suspend fun readHistoryAllocations(
        model: IsRootDataModel,
        key: Key<IsRootDataModel>,
        creationVersion: ULong,
        toVersion: ULong,
        maxVersions: UInt,
    ): HistoryBackupAllocations {
        requireOpen()
        if (!supportsHistoryAllocations) throw RequestException("Remote store does not support history allocation export")
        val payload = readNonFlowResponseBytes("history allocation export", validateResponse = ::verifyTypedResponseSchema) {
            httpClient.prepareGet(buildUrl(baseUrl, RemoteStoreProtocol.historyAllocationsPath)) {
                url.parameters.append("model", model.Meta.name)
                url.parameters.append("key", key.toString())
                url.parameters.append("creationVersion", creationVersion.toString())
                url.parameters.append("toVersion", toVersion.toString())
                url.parameters.append("maxVersions", maxVersions.toString())
                headers {
                    appendSchemaBinding()
                    append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                    appendStoreHeaders(bearerToken)
                }
            }
        }
        val result = RemoteStoreCodec.decode(RemoteHistoryAllocations.Serializer, payload, null)
        val collector = HistoryAllocationCollector(model, creationVersion, toVersion, maxVersions)
        for ((version, reference, maximum) in result.entries) {
            if (version > toVersion) throw RequestException("Remote allocation export exceeds its snapshot boundary")
            collector.add(version, reference.bytes, maximum.bytes)
        }
        return collector.snapshot()
    }

    override suspend fun verifyHistoryBackupCoverage(model: IsRootDataModel, toVersion: ULong) {
        requireOpen()
        if (!supportsHistoryBackupCoverage) throw RequestException("Remote store does not support history backup coverage")
        val result = streamingRequests.run {
            readNonFlowResponseBytes("history backup coverage", maxBytes = ULong.SIZE_BYTES, timeoutMillis = STORE_COVERAGE_CHECK_TIMEOUT_MILLIS,
                validateResponse = ::verifyTypedResponseSchema) {
                httpClient.prepareGet(buildUrl(baseUrl, RemoteStoreProtocol.historyBackupCoveragePath)) {
                    url.parameters.append("model", model.Meta.name)
                    url.parameters.append("toVersion", toVersion.toString())
                    headers {
                        appendSchemaBinding()
                        append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                        appendStoreHeaders(bearerToken)
                    }
                }
            }
        }
        if (!result.contentEquals(RemoteStoreCodec.encodeVersion(toVersion))) {
            throw RequestException("Remote store acknowledged a different history backup cutoff")
        }
    }

    override suspend fun retainedDeletedLifetimes(model: IsRootDataModel, offset: Int): List<RetainedDeletedLifetime> {
        requireOpen()
        val retainsDeletedLifetimes = supportsRetainedDeletedLifetimes
            ?: throw RequestException("Remote store cannot verify deleted record lifetimes. Upgrade the server before merging unique history.")
        if (!retainsDeletedLifetimes) return emptyList()
        val bytes = readNonFlowResponseBytes("retained deletion history", validateResponse = ::verifyTypedResponseSchema) {
            httpClient.prepareGet(buildUrl(baseUrl, RemoteStoreProtocol.retainedDeletedLifetimesPath)) {
                url.parameters.append("model", model.Meta.name)
                url.parameters.append("offset", offset.toString())
                headers {
                    appendSchemaBinding()
                    append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                    appendStoreHeaders(bearerToken)
                }
            }
        }
        return RemoteStoreCodec.decode(RemoteRetainedDeletedLifetimes.Serializer, bytes, null).entries.map {
            if (it.key.size != model.Meta.keyByteSize || it.createdAt > it.deletedAt || it.deletedAt >= ULong.MAX_VALUE - 1uL) {
                throw RequestException("Invalid remote retained record lifetime for ${model.Meta.name}")
            }
            RetainedDeletedLifetime(Key(it.key.bytes), it.createdAt, it.deletedAt)
        }
    }

    override suspend fun captureSnapshotVersion(): ULong {
        requireOpen()
        if (!supportsSnapshotVersion) {
            throw RequestException("Remote store does not provide an authoritative snapshot version")
        }
        val responseBytes = readNonFlowResponseBytes("snapshot version", validateResponse = ::verifyTypedResponseSchema) {
            httpClient.prepareGet(buildUrl(baseUrl, RemoteStoreProtocol.snapshotVersionPath)) {
                headers {
                    appendSchemaBinding()
                    append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                    appendStoreHeaders(bearerToken)
                }
            }
        }
        return try {
            RemoteStoreCodec.decodeVersion(responseBytes)
        } catch (error: IllegalArgumentException) {
            throw IllegalStateException("Remote store returned an invalid snapshot version", error)
        }
    }

    override suspend fun getMigrationStatuses(): Map<UInt, MigrationRuntimeStatus> =
        executeMigrationAdmin(RemoteMigrationRequest(RemoteMigrationOperation.Status)).statuses

    override suspend fun getMigrationMetrics(): Map<UInt, MigrationMetrics> =
        executeMigrationAdmin(RemoteMigrationRequest(RemoteMigrationOperation.Status)).metrics

    override suspend fun getMigrationSnapshot(): MigrationAdminSnapshot {
        val response = executeMigrationAdmin(RemoteMigrationRequest(RemoteMigrationOperation.Status))
        return MigrationAdminSnapshot(response.statuses, response.metrics)
    }

    override suspend fun requestMigrationPause(modelId: UInt): Boolean =
        executeMigrationAdmin(RemoteMigrationRequest(RemoteMigrationOperation.Pause, modelId)).accepted == true

    override suspend fun requestMigrationResume(modelId: UInt): Boolean =
        executeMigrationAdmin(RemoteMigrationRequest(RemoteMigrationOperation.Resume, modelId)).accepted == true

    override suspend fun requestMigrationCancel(modelId: UInt, reason: String): Boolean =
        executeMigrationAdmin(RemoteMigrationRequest(RemoteMigrationOperation.Cancel, modelId, reason)).accepted == true

    private suspend fun executeMigrationAdmin(request: RemoteMigrationRequest): RemoteMigrationResponse {
        requireOpen()
        val responseBytes = readNonFlowResponseBytes("migration administration") {
            httpClient.preparePost(buildUrl(baseUrl, RemoteStoreProtocol.migrationsPath)) {
                headers {
                    append(HttpHeaders.ContentType, RemoteStoreProtocol.contentType)
                    append(HttpHeaders.Accept, RemoteStoreProtocol.contentType)
                    appendStoreHeaders(bearerToken)
                }
                setBody(RemoteMigrationAdminCodec.encodeRequest(request))
            }
        }
        return RemoteMigrationAdminCodec.decodeResponse(
            responseBytes,
            request.operation,
        )
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            streamingRequests.close()
            if (!closed.compareAndSet(expect = false, update = true)) return@withContext
            try {
                listeners.close()
            } finally {
                try {
                    sshTunnel?.close()
                } finally {
                    if (ownsClient) {
                        httpClient.close()
                    }
                }
            }
        }
    }

    override suspend fun closeAllListeners() {
        listeners.closeAll()
    }

    private suspend fun registerLocalDataModels(models: Collection<IsRootDataModel>) {
        definitionsMutex.withLock {
            val pending = mutableMapOf<String, IsRootDataModel>()
            models.forEach { model ->
                if (isDecodedRemoteModel(model)) {
                    return@forEach
                }
                validateLocalModelCompatibility(model)
                val existing = pending[model.Meta.name] ?: localDataModelsByName[model.Meta.name]
                if (existing != null && existing !== model) {
                    throw IllegalArgumentException(
                        "Remote store model `${model.Meta.name}` was already bound to a different local definition"
                    )
                }
                if (existing == null) pending[model.Meta.name] = model
            }
            localDataModelsByName.putAll(pending)
        }
    }

    private fun requireOpen() {
        check(!closed.value) { "Remote store is closed" }
    }

    private suspend fun <T> withReadSchemaRetry(readOnly: Boolean, execute: suspend (String?) -> T): T {
        if (!readOnly) return execute(stateSchema)
        val schema = readSchema.value
        return try {
            execute(schema)
        } catch (error: RemoteHttpStatusException) {
            if (!refreshReadSchema(error, schema)) throw error
            execute(readSchema.value)
        }
    }

    // Read operations, including receipt lookups, can refresh the route binding.
    // The advertised definitions and capabilities must still match byte for byte.
    private suspend fun refreshReadSchema(error: Throwable, attemptedSchema: String?): Boolean {
        if (attemptedSchema == null || error !is RemoteHttpStatusException || error.status != HttpStatusCode.Conflict) return false
        return readSchemaMutex.withLock {
            if (readSchema.value != attemptedSchema) return@withLock true
            // An older server may have ignored the original opt-in. Keep that view
            // on refresh so an upgrade cannot change the active client's capabilities.
            val info = fetchInfo(httpClient, baseUrl, bearerToken,
                requestReadCapabilities = supportsMapValueGraphs || supportsScanPages)
            val replacement = info.stateSchema
            if (replacement == null || replacement == attemptedSchema || !info.bytes.contentEquals(initialInfoBytes) ||
                supportsRowStream && !info.supportsRowStream ||
                transactionReceiptStoreId != null && transactionReceiptStoreId != info.transactionReceiptStoreId
            ) {
                return@withLock false
            }
            readSchema.value = replacement
            true
        }
    }

    private fun HeadersBuilder.appendTypedRequestHeaders(schema: String? = stateSchema) {
        append(HttpHeaders.ContentType, if (schema == null) RemoteStoreProtocol.contentType else RemoteStoreProtocol.schemaBoundRequestContentType)
        schema?.let { append(RemoteStoreProtocol.stateSchemaHeader, it) }
    }

    private fun HeadersBuilder.appendSchemaBinding() {
        stateSchema?.let { append(RemoteStoreProtocol.stateSchemaHeader, it) }
    }

    private fun verifyTypedResponseSchema(response: HttpResponse) = verifyResponseSchema(response, stateSchema)

    private fun verifyResponseSchema(response: HttpResponse, schema: String?) {
        if (schema != null && response.headers[RemoteStoreProtocol.stateSchemaHeader] != schema) {
            throw RequestException("Remote response schema binding is missing or stale; reconnect to refresh definitions")
        }
    }

    private fun validateLocalModelCompatibility(model: IsRootDataModel) {
        val remoteModel = dataModelIdsByString[model.Meta.name]?.let(dataModelsById::get) ?: return
        val reasons = mutableListOf<String>()
        if (model.isMigrationNeeded(remoteModel, migrationReasons = reasons) is MigrationStatus.NeedsMigration) {
            throw IllegalArgumentException(
                "Remote store model `${model.Meta.name}` is incompatible with the local definition: " +
                    reasons.joinToString("; ")
            )
        }
    }

    private fun orderedScanStart(request: ScanUpdatesRequest<*>?, payload: ByteArray): OrderedScanStart {
        if (request?.startKey == null) return OrderedScanStart.Stable
        // Compatible client definitions can omit or reorder indexes. Plan with the server's request binding.
        val model = dataModelIdsByString[request.dataModel.Meta.name]?.let(dataModelsById::get) ?: return OrderedScanStart.Unknown
        val scan = if (model === request.dataModel) request else {
            val requests = RemoteStoreCodec.decode(Requests.Serializer, payload, requestContext(model))
            val rawRequests: List<Any> = requests.requests
            val raw = rawRequests.single()
            (if (raw is ObjectValues<*, *>) raw.toDataObject() else raw) as ScanUpdatesRequest<*>
        }
        return scan.orderedScanStart()
    }

    private fun requestContext(
        dataModel: IsRootDataModel,
        localModels: Collection<IsRootDataModel> = listOf(dataModel),
    ): RequestContext {
        val requestDefinitions = DefinitionsConversionContext(
            DefinitionsContext(
                dataModels = definitionsContext.dataModels.toMutableMap(),
                enums = definitionsContext.enums.toMutableMap(),
                currentDefinitionName = definitionsContext.currentDefinitionName,
                typeEnums = definitionsContext.typeEnums.toMutableMap(),
            )
        )
        // Batches of scans often repeat the same model. Keep identity and override order intact.
        var previous: IsRootDataModel? = null
        for (model in localModels) {
            if (model === previous) continue
            previous = model
            if (!isDecodedRemoteModel(model)) {
                requestDefinitions.dataModels[model.Meta.name] = DataModelReference(model)
            }
        }
        return RequestContext(requestDefinitions, dataModel = dataModel)
    }

    private fun isDecodedRemoteModel(model: IsRootDataModel): Boolean =
        dataModelsById.values.any { it === model }
}

internal fun isRetryableRemoteFlowFailure(error: Throwable): Boolean =
    error is RemoteFlowDisconnectedException ||
        error is IOException ||
        (error is RemoteHttpStatusException && error.status == HttpStatusCode.ServiceUnavailable)

internal open class RemoteHttpStatusException(
    val status: HttpStatusCode,
    message: String,
) : IllegalStateException(message)

private class RemoteReadBudgetExceeded(status: HttpStatusCode, message: String) :
    RemoteHttpStatusException(status, message), DataStoreReadBudgetExceeded

/** The remote server reports that a mutation may have committed but its result is unavailable. */
class RemoteMutationOutcomeUnknownException(message: String) : IllegalStateException(message)

/** The server completed the leading requests in a batch but could not return the full batch response. */
class RemoteBatchOutcomeUnknownException(
    val completedRequestCount: Int,
    message: String,
) : IllegalStateException(message)

private fun HeadersBuilder.appendStoreHeaders(bearerToken: String?) {
    append(RemoteStoreProtocol.valueStorageFormatHeader, StorageFormat.CURRENT.toString())
    if (bearerToken != null) {
        append(HttpHeaders.Authorization, "Bearer $bearerToken")
    }
}

internal class RemoteListenerRegistry {
    private val mutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val listeners = mutableSetOf<RemoteFlowHandle>()
    private val jobs = mutableSetOf<Job>()
    private var closed = false

    suspend fun add(handle: RemoteFlowHandle) = mutex.withLock {
        if (closed) handle.close() else listeners.add(handle)
    }

    suspend fun remove(handle: RemoteFlowHandle) = mutex.withLock { listeners.remove(handle) }

    suspend fun add(job: Job) = mutex.withLock {
        if (closed) job.cancel() else jobs.add(job)
    }

    suspend fun remove(job: Job) = mutex.withLock { jobs.remove(job) }

    suspend fun track(job: Job, onCompletion: (Throwable?) -> Unit) {
        add(job)
        job.invokeOnCompletion { cause ->
            cleanupScope.launch {
                remove(job)
            }
            onCompletion(cause)
        }
    }

    internal suspend fun trackedJobCount(): Int = mutex.withLock { jobs.size }

    suspend fun closeAll() {
        val (handles, flowJobs) = mutex.withLock {
            val handles = listeners.toList()
            val flowJobs = jobs.toList()
            listeners.clear()
            jobs.clear()
            handles to flowJobs
        }
        cancelAndJoin(flowJobs, handles)
    }

    suspend fun close() {
        val (handles, flowJobs) = mutex.withLock {
            closed = true
            val handles = listeners.toList()
            val flowJobs = jobs.toList()
            listeners.clear()
            jobs.clear()
            handles to flowJobs
        }
        cancelAndJoin(flowJobs, handles)
        cleanupScope.cancel()
    }

    private suspend fun cancelAndJoin(flowJobs: List<Job>, handles: List<RemoteFlowHandle>) {
        val currentJob = currentCoroutineContext()[Job]
        // Cancel reconnect loops before a closed channel can look like a retryable disconnect.
        flowJobs.forEach { it.cancel() }
        handles.forEach { it.close() }
        flowJobs.filterNot { it === currentJob }.forEach { it.join() }
    }
}

internal data class RemoteFlowHandle(
    val response: HttpResponse,
    val channel: ByteReadChannel,
) {
    fun close() {
        channel.cancel(null)
        response.call.cancel()
    }
}

private data class InfoResult(
    val info: RemoteStoreInfo,
    val definitionsContext: ContainsDefinitionsContext,
    val stateSchema: String?,
    val bytes: ByteArray,
    val transactionReceiptStoreId: String?,
    val supportsRowStream: Boolean,
)

internal suspend fun requireSuccess(response: HttpResponse, operation: String) {
    if (response.status.value !in 200..299) {
        response.headers[RemoteStoreProtocol.completedRequestCountHeader]
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?.let { completedRequestCount ->
                response.call.cancel()
                throw RemoteBatchOutcomeUnknownException(
                    completedRequestCount,
                    "Remote store $operation completed the first $completedRequestCount batch request(s), but did not return the full batch response",
                )
            }
        if (response.headers[RemoteStoreProtocol.mutationOutcomeHeader] == "unknown") {
            response.call.cancel()
            throw RemoteMutationOutcomeUnknownException(
                "Remote store $operation may have committed the mutation, but did not return a usable response"
            )
        }
        val bodyPreview = runCatchingNonFatal { readErrorPreview(response) }
            .getOrNull()
            ?.replace(Regex("\\s+"), " ")
            ?.take(200)
        val suffix = if (bodyPreview.isNullOrBlank()) "" else ": $bodyPreview"
        val message = "Remote store $operation failed with HTTP ${response.status.value} ${response.status.description}$suffix"
        if ((response.status == HttpStatusCode.BadRequest || response.status == HttpStatusCode.PayloadTooLarge) &&
            response.headers[RemoteStoreProtocol.readBudgetExceededHeader] == RemoteStoreProtocol.readBudgetExceededVersion
        ) {
            throw RemoteReadBudgetExceeded(response.status, message)
        }
        throw RemoteHttpStatusException(response.status, message)
    }
}

private suspend fun readErrorPreview(response: HttpResponse): String {
    val bytes = response.bodyAsChannel()
        .readBoundedBytes(MAX_ERROR_PREVIEW_BYTES + 1)
    response.call.cancel()
    return bytes.copyOf(minOf(bytes.size, MAX_ERROR_PREVIEW_BYTES)).decodeToString()
}

internal fun requireContentType(response: HttpResponse, expected: String, operation: String) {
    val actual = response.headers[HttpHeaders.ContentType]
        ?.substringBefore(';')
        ?.trim()
        ?: throw IllegalStateException("Remote store $operation missing Content-Type header")
    if (!actual.equals(expected, ignoreCase = true)) {
        throw IllegalStateException("Remote store $operation returned unexpected Content-Type `$actual` (expected `$expected`)")
    }
}

private suspend fun readResponseBytes(
    response: HttpResponse,
    operation: String,
    maxBytes: Int = MAX_FRAME_SIZE_BYTES,
): ByteArray {
    val expectedSize = validateResponseLength(response, operation, maxBytes)
    val bytes = response.bodyAsChannel()
        .readBoundedBytes(maxBytes + 1, expectedSize)
    if (bytes.size > maxBytes) {
        response.call.cancel()
        throw IllegalStateException("Remote store $operation response exceeds max size: ${bytes.size} > $maxBytes")
    }
    return bytes
}

private fun validateResponseLength(response: HttpResponse, operation: String, maxBytes: Int): Int? {
    val rawContentLength = response.headers[HttpHeaders.ContentLength]
    val contentLength = rawContentLength?.toLongOrNull()
    if (rawContentLength != null) {
        if (contentLength == null || contentLength < 0L) {
            response.call.cancel()
            throw IllegalStateException("Remote store $operation response has invalid Content-Length header")
        }
        if (contentLength > maxBytes.toLong()) {
            response.call.cancel()
            throw IllegalStateException("Remote store $operation response exceeds max size: $contentLength > $maxBytes")
        }
    }
    return contentLength?.toInt()
}

/** Decode one bounded frame at a time, retaining no whole-batch wire buffer. */
internal suspend fun <T> readExecuteFrames(
    channel: ByteReadChannel,
    frameCount: Int,
    maxBytes: Int = MAX_BATCH_RESPONSE_BODY_BYTES,
    decode: (ByteArray, Int) -> T,
): List<T> {
    val responses = ArrayList<T>(frameCount)
    val prefix = ByteArray(4)
    var consumed = 0
    repeat(frameCount) { index ->
        try {
            channel.readFully(prefix, 0, prefix.size)
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            throw IllegalStateException("Missing response length prefix for batch item $index", error)
        }
        val length = requireNotNull(RemoteStoreCodec.readLengthPrefix(prefix, 0)).length
        check(length > 0) { "Invalid response length prefix: $length" }
        check(length <= MAX_FRAME_SIZE_BYTES) { "Response frame exceeds max size: $length > $MAX_FRAME_SIZE_BYTES" }
        check(consumed <= maxBytes - prefix.size && length <= maxBytes - consumed - prefix.size) {
            "Remote store execute response exceeds max size: limit is $maxBytes"
        }
        val frame = try {
            if (length <= RemoteStoreProtocol.smallBatchResponseBytes) {
                ByteArray(length).also { channel.readFully(it, 0, it.size) }
            } else {
                // A prefix is only a claim. Allocate large payloads as their bytes
                // arrive, retaining the direct array path for bounded small frames.
                channel.readBoundedBytes(length).also {
                    check(it.size == length) { "Expected $length bytes, received ${it.size}" }
                }
            }
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            throw IllegalStateException("Response payload truncated for batch item $index", error)
        }
        consumed += prefix.size + length
        responses += decode(frame, index)
    }
    check(channel.readAvailable(prefix, 0, 1) == -1) { "Response contains trailing bytes after payload" }
    channel.closedCause?.let { throw it }
    return responses
}

internal suspend fun ByteReadChannel.readBoundedBytes(limit: Int, expectedSize: Int? = null): ByteArray {
    // Large Content-Length headers must not allocate an unread response body.
    if (expectedSize != null && expectedSize <= RemoteStoreProtocol.smallBatchResponseBytes) {
        val bytes = ByteArray(expectedSize)
        var offset = 0
        while (offset < bytes.size) {
            val count = readAvailable(bytes, offset, bytes.size - offset)
            if (count < 0) {
                closedCause?.let { throw it }
                return bytes.copyOf(offset)
            }
            offset += count
        }
        val extra = ByteArray(1)
        if (readAvailable(extra, 0, 1) < 0) {
            closedCause?.let { throw it }
            return bytes
        }
        // Keep the bounded actual-body behavior when a transport supplies a mismatched header.
        return combineToByteArray(bytes, extra, readBoundedBytes(limit - bytes.size - 1))
    }
    // Stop at the bound without waiting for another byte or EOF.
    // Transfer channel segments directly, without an intermediate byte array.
    val result = readBuffer(limit.toLong())
    closedCause?.let { throw it }
    return result.readByteArray()
}

private suspend fun readNonFlowResponseBytes(
    operation: String,
    maxBytes: Int = MAX_FRAME_SIZE_BYTES,
    timeoutMillis: Long = NON_FLOW_REQUEST_TIMEOUT_MILLIS,
    validateResponse: (HttpResponse) -> Unit = {},
    request: suspend () -> HttpStatement,
): ByteArray = executeNonFlowRequest(timeoutMillis, request) { statement ->
    statement.execute { response ->
        requireSuccess(response, operation)
        validateResponse(response)
        requireContentType(response, RemoteStoreProtocol.contentType, operation)
        readResponseBytes(response, operation, maxBytes)
    }
}

internal suspend fun <Response, Result> executeNonFlowRequest(
    timeoutMillis: Long = NON_FLOW_REQUEST_TIMEOUT_MILLIS,
    request: suspend () -> Response,
    consumeResponse: suspend (Response) -> Result,
): Result = withTimeout(timeoutMillis) {
    ensureActive()
    consumeResponse(request())
}

private const val MAX_FRAME_SIZE_BYTES = 16 * 1024 * 1024
private const val MAX_REQUEST_BODY_BYTES = 16 * 1024 * 1024
private const val NON_FLOW_REQUEST_TIMEOUT_MILLIS = 30_000L
private const val STORE_COVERAGE_CHECK_TIMEOUT_MILLIS = 300_000L
private const val MAX_BATCH_RESPONSE_BODY_BYTES = 64 * 1024 * 1024
private const val MAX_ERROR_PREVIEW_BYTES = 4096

internal suspend fun readFrameLength(
    channel: ByteReadChannel,
    lengthBuffer: ByteArray,
): RemoteStoreCodec.LengthResult? {
    val read = channel.readAvailable(lengthBuffer, 0, lengthBuffer.size)
    if (read == -1) return null
    if (read < lengthBuffer.size) {
        runCatching {
            channel.readFully(lengthBuffer, read, lengthBuffer.size - read)
        }.getOrElse {
            it.rethrowIfFatal()
            throw RemoteFlowDisconnectedException("Stream ended while reading frame length prefix", it)
        }
    }
    return RemoteStoreCodec.readLengthPrefix(lengthBuffer, 0)
}

internal suspend fun readFramePayload(
    channel: ByteReadChannel,
    payload: ByteArray,
) {
    runCatching {
        channel.readFully(payload, 0, payload.size)
    }.getOrElse {
        it.rethrowIfFatal()
        throw RemoteFlowDisconnectedException("Stream ended while reading frame payload", it)
    }
}

private object EmptyRemoteTransactionAnchor : RootDataModel<EmptyRemoteTransactionAnchor>()
