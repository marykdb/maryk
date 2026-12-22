package maryk.datastore.shared

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import maryk.core.exceptions.RequestException
import maryk.core.query.changes.Check
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.AtomicRequestLimitException
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus

/** Targets are soft for one indivisible request. Backend limits always apply. */
data class WriteStreamOptions(
    val targetBytes: Int = 768 * 1024,
    val maxItems: Int = 500,
    val maxBufferDuration: Duration = 250.milliseconds,
) {
    init {
        require(targetBytes > 0 && maxItems > 0 && maxBufferDuration.isPositive())
    }
}

data class WriteStreamProgress(
    val committedItems: Long = 0,
    val committedBatches: Long = 0,
    val committedBytes: Long = 0,
    val retries: Long = 0,
    val lastVersion: ULong? = null,
)

sealed interface WriteStreamResult {
    val progress: WriteStreamProgress

    data class Completed(override val progress: WriteStreamProgress) : WriteStreamResult

    /** Zero-based source positions. A source or observer failure may have no offending request. */
    data class Failed(
        override val progress: WriteStreamProgress,
        val failedItem: Long? = null,
        val response: TransactionResponse? = null,
        val cause: Throwable? = null,
    ) : WriteStreamResult {
        val batchStart: Long get() = progress.committedItems
        val failure: AtomicFailure? get() = response?.failure
    }

    /** Resolve this exact transaction before deciding where to resume. */
    data class OutcomeUnknown(
        override val progress: WriteStreamProgress,
        val transaction: Transaction,
        val batchSize: Int,
    ) : WriteStreamResult
}

internal class PreparedWrite(val member: TransactionRequest, val bytes: Int)

private class PreparationFailure(override val cause: Throwable) : Exception(cause)

private fun IsDataStore.prepareWrite(request: IsStoreRequest<*, *>): PreparedWrite {
    require(request is AddRequest<*> || request is ChangeRequest<*> || request is DeleteRequest<*>) {
        "writeStream supports Add, Change and Delete"
    }
    // Use the caller's typed definition even for a remote store. Freeze mutable operands
    // and allocate generated keys once, before the upstream emit returns.
    val model = request.dataModel
    val codec = AtomicReceiptCodec(mapOf(dataModelIdsByString.getValue(model.Meta.name) to model))
    val member = codec.snapshotTransactionRequest(TransactionRequest("stream", listOf(request)))
    return PreparedWrite(member, codec.transactionMemberBytes(member))
}

/**
 * Collect once, committing independent groups in source order. One item is one request,
 * including all objects it contains. There is at most one pending send beyond the group.
 * [onCommitted] runs outside the transaction and cannot roll back a confirmed batch.
 * Cancellation propagates. Never restart an uncertain commit with a fresh transaction ID.
 */
suspend fun IsDataStore.writeStream(
    requests: Flow<IsStoreRequest<*, *>>,
    options: WriteStreamOptions = WriteStreamOptions(),
    onCommitted: suspend (WriteStreamProgress) -> Unit = {},
): WriteStreamResult = coroutineScope {
    check(currentTransaction(this@writeStream) == null) { "writeStream requires independent transactions" }
    val limits = transactionCapabilities ?: return@coroutineScope WriteStreamResult.Failed(
        WriteStreamProgress(), response = TransactionResponse(TransactionStatus.Unsupported)
    )
    val writer = StreamWriter(this@writeStream, limits, options, onCommitted)
    val input = Channel<PreparedWrite>()
    val producer = launch {
        try {
            requests.collect { request ->
                val item = try {
                    prepareWrite(request)
                } catch (error: Throwable) {
                    error.rethrowIfFatal()
                    throw PreparationFailure(error)
                }
                input.send(item)
            }
            input.close()
        } catch (error: Throwable) {
            input.close(error)
            error.rethrowIfFatal()
        }
    }
    try {
        writer.consume(input)
    } finally {
        producer.cancel()
    }
}

private class StreamWriter(
    private val store: IsDataStore,
    private val limits: TransactionCapabilities,
    private val options: WriteStreamOptions,
    private val onCommitted: suspend (WriteStreamProgress) -> Unit,
) {
    private var progress = WriteStreamProgress()
    private var maxItems = minOf(options.maxItems, limits.maxOperations.toInt())
    private val target = minOf(options.targetBytes.toLong(), limits.storage.maxRequestBytes.toLong())
    private val pending = mutableListOf<PreparedWrite>()
    private var started: TimeMark? = null
    private var bytes = 0L
    private var mutations = 0L
    private var keys = 0L

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun next(input: Channel<PreparedWrite>): ChannelResult<PreparedWrite>? {
        val start = started ?: return input.receiveCatching()
        if (options.maxBufferDuration.isInfinite()) return input.receiveCatching()
        val left = options.maxBufferDuration - start.elapsedNow()
        if (!left.isPositive()) return null
        return select {
            onTimeout(left) { null }
            input.onReceiveCatching { it }
        }
    }

    suspend fun consume(input: Channel<PreparedWrite>): WriteStreamResult {
        while (true) {
            val received = next(input)
            if (received == null) {
                flush()?.let { return it }
                continue
            }
            if (received.isClosed) {
                received.exceptionOrNull()?.let { source ->
                    source.rethrowIfFatal()
                    if (source !is PreparationFailure) return WriteStreamResult.Failed(progress, cause = source)
                    val error = source.cause
                    val response = when (error) {
                        is AtomicAbort -> error.response.asTransactionResponse()
                        is AtomicRequestLimitException -> TransactionResponse(TransactionStatus.Aborted,
                            failure = AtomicFailure(AtomicFailureCode.LimitExceeded, error.limit,
                                error.maximum.toULong(), error.actual.toULong()))
                        else -> null
                    }
                    return WriteStreamResult.Failed(progress, progress.committedItems + pending.size, response, error)
                }
                return flush() ?: WriteStreamResult.Completed(progress)
            }
            val item = received.getOrThrow()
            if (pending.isNotEmpty() && (bytes + item.bytes > target ||
                mutations + item.member.mutationCount.toLong() > limits.storage.maxMutations.toLong() ||
                keys + item.member.readKeyCount.toLong() > limits.maxReadKeys.toLong())
            ) flush()?.let { return it }
            if (pending.isEmpty()) started = TimeSource.Monotonic.markNow()
            pending += item
            bytes += item.bytes
            mutations += item.member.mutationCount.toLong()
            keys += item.member.readKeyCount.toLong()
            if (pending.size >= maxItems || bytes >= target || mutations >= limits.storage.maxMutations.toLong() ||
                keys >= limits.maxReadKeys.toLong()
            ) flush()?.let { return it }
        }
    }

    private suspend fun flush(): WriteStreamResult? {
        if (pending.isEmpty()) return null
        commit(pending)?.let { return it }
        pending.clear()
        started = null
        bytes = 0
        mutations = 0
        keys = 0
        return null
    }

    // Atomic execution checks preconditions before running any mutation and uses
    // one version. Preserve ordered validation for guarded and dependent requests.
    private fun PreparedWrite.isAtomicCandidate(): Boolean {
        if (member.mutationCount != 1u) return false
        return when (val write = member.requests.single()) {
            is AddRequest<*> -> true
            is ChangeRequest<*> -> write.objects.singleOrNull()?.let { change ->
                change.lastVersion == null && change.changes.none { it is Check }
            } == true
            is DeleteRequest<*> -> !write.hardDelete && write.lastVersion == null
            else -> false
        }
    }

    private suspend fun openBatch(batch: List<PreparedWrite>): Transaction {
        val atomic = store.atomicCapabilities ?: return store.beginTransaction()
        if (batch.size.toUInt() > minOf(atomic.maxMutations, limits.storage.maxMutations) ||
            !batch.all { it.isAtomicCandidate() }
        ) return store.beginTransaction()

        // TransactionRequest validates the same distinct targets and mutation rules
        // as AtomicRequest. Fall back only before submission, never after a lost reply.
        val id = Uuid.random().toString()
        val request = try {
            TransactionRequest(id, batch.map { it.member.requests.single() }, commit = true, initialStateChecks = true)
        } catch (_: RequestException) {
            return store.beginTransaction()
        }
        val tx = Transaction(store, id, null, limits, readOnly = false, directCommit = request)
        return if (requireNotNull(tx.directCommitBytes).toLong() <= atomic.maxRequestBytes.toLong()) tx
        else store.beginTransaction()
    }

    private suspend fun commit(batch: List<PreparedWrite>): WriteStreamResult? {
        var encoded = 0
        val response = try {
            val result = store.retryTransaction(open = { openBatch(batch) }, onRetry = {
                progress = progress.copy(retries = progress.retries + 1)
            }) { tx ->
                encoded = tx.directCommitBytes ?: run {
                    for (item in batch) tx.stagePrepared(item)
                    tx.encodedRequestSize().requestBytes
                }
            }
            if (result.commit.status != TransactionStatus.OutcomeUnknown) result.commit else {
                val resolved = try {
                    result.transaction.resolveCommit()
                } catch (error: CancellationException) {
                    throw TransactionCancellationException(result.transaction, error)
                }
                if (resolved.status == TransactionStatus.OutcomeUnknown) {
                    return WriteStreamResult.OutcomeUnknown(progress, result.transaction, batch.size)
                }
                resolved
            }
        } catch (error: TransactionException) {
            error.response
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            return WriteStreamResult.Failed(progress, cause = error)
        }
        if (response.status == TransactionStatus.Committed) {
            progress = progress.copy(
                committedItems = progress.committedItems + batch.size,
                committedBatches = progress.committedBatches + 1,
                committedBytes = progress.committedBytes + encoded,
                lastVersion = response.version,
            )
            try {
                onCommitted(progress)
            } catch (error: Throwable) {
                error.rethrowIfFatal()
                return WriteStreamResult.Failed(progress, cause = error)
            }
            return null
        }
        // Only a definitive rejection of an aggregate budget permits new transaction IDs.
        if (batch.size > 1 && response.status == TransactionStatus.Aborted &&
            response.failure?.code == AtomicFailureCode.LimitExceeded && response.failure?.limit in aggregateLimits
        ) {
            val middle = batch.size / 2
            maxItems = minOf(maxItems, middle)
            return commit(batch.subList(0, middle)) ?: commit(batch.subList(middle, batch.size))
        }
        val index = response.failedRequestIndex?.toLong() ?: if (batch.size == 1) 0L else null
        return WriteStreamResult.Failed(progress, index?.plus(progress.committedItems), response)
    }
}

private val aggregateLimits = setOf(
    "operations", "mutations", "readKeys", "requestBytes", "responseBytes", "workBytes", "stagedNodes", "transactionBytes"
)
