package maryk.datastore.shared

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.SendChannel
import maryk.core.query.ValuesWithMetaData
import maryk.core.models.IsRootDataModel
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.responses.IsResponse
import maryk.datastore.shared.updates.FlowSnapshotBoundary

/** A combination of a store [request] and a deferred [response]. Can be passed to a StoreExecutor */
class StoreAction<DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse>(
    val request: RQ,
    val response: CompletableDeferred<RP>,
    val onBeforeReadContext: (suspend () -> Unit)? = null,
    val onFlowSnapshotBoundary: (suspend (FlowSnapshotBoundary) -> Unit)? = null,
) {
    /** Opaque backend context captured when the request is submitted. */
    val executionContext: Any?
        get() = capturedExecutionContext

    private var capturedExecutionContext: Any? = null

    /** Adds backend request context without changing the legacy JVM constructor. */
    constructor(
        request: RQ,
        response: CompletableDeferred<RP>,
        onBeforeReadContext: (suspend () -> Unit)?,
        onFlowSnapshotBoundary: (suspend (FlowSnapshotBoundary) -> Unit)?,
        executionContext: Any?,
    ) : this(request, response, onBeforeReadContext, onFlowSnapshotBoundary) {
        capturedExecutionContext = executionContext
    }

    var scanCapture: ScanPageCapture? = null
        private set

    /** A retried read attempt must not append to metadata from its predecessor. */
    fun withScanCapture(capture: ScanPageCapture?) = apply {
        capture?.reset()
        scanCapture = capture
    }

    internal var rowOutput: SendChannel<List<ValuesWithMetaData<DM>>>? = null
    internal var shareResidentStrings = false

    internal var isReferencedViewRead = false

    /** Whether this read produces a subscription's opening response. */
    val isFlowSnapshotRead get() = onFlowSnapshotBoundary != null && !isReferencedViewRead
}
