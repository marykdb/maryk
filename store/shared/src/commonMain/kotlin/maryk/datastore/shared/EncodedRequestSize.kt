package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.TransactionRequest

/**
 * Exact ProtoBuf lengths for the store's byte checks. A direct atomic submission has
 * a second envelope when converted to a transaction. These exclude transport framing,
 * responses and state-dependent storage work. A fit alone never guarantees acceptance.
 */
data class EncodedRequestSize(
    val requestBytes: Int,
    val maxRequestBytes: Int,
    val transactionBytes: Int = requestBytes,
) {
    init {
        require(requestBytes >= 0 && transactionBytes >= 0 && maxRequestBytes >= 0)
    }

    val fits: Boolean get() = maxOf(requestBytes, transactionBytes) <= maxRequestBytes
}

/** Use the same guarded journal for sizing and execution on every built-in engine. */
fun AtomicRequest.asTransactionRequest() = TransactionRequest(
    changeSetId, requests, commit = true, initialGuards = guards, initialStateChecks = true,
)

/** Measure the prepared request without submitting it or acquiring a store revision. */
fun IsDataStore.encodedRequestSize(request: TransactionRequest): EncodedRequestSize {
    val storage = transactionCapabilities?.storage ?: throw RequestException("Transactions are unsupported")
    val bytes = AtomicReceiptCodec(dataModelsById).transactionRequestBytes(request)
    return EncodedRequestSize(bytes, minOf(storage.maxRequestBytes, MAX_ATOMIC_BYTES.toUInt()).toInt())
}

/** Inside a transaction this measures the prospective commit including the expanded checks. */
suspend fun IsDataStore.encodedRequestSize(request: AtomicRequest): EncodedRequestSize {
    currentTransaction(this)?.let { return it.encodedRequestSize(request) }
    val storage = atomicCapabilities ?: throw RequestException("Atomic requests are unsupported")
    val codec = AtomicReceiptCodec(dataModelsById)
    val outer = codec.atomicRequestBytes(request)
    // The store decodes the submitted atomic envelope before building its journal.
    val normalized = if (outer in 0..MAX_ATOMIC_BYTES) codec.snapshotAtomicRequest(request) else request
    return EncodedRequestSize(
        outer, minOf(storage.maxRequestBytes, MAX_ATOMIC_BYTES.toUInt()).toInt(),
        codec.transactionRequestBytes(normalized.asTransactionRequest()),
    )
}
