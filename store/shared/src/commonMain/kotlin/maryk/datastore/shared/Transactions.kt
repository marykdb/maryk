package maryk.datastore.shared

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.query.changes.Check
import maryk.core.query.changes.change
import maryk.core.query.requests.AddRequest
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.AtomicRequestLimitException
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.DeleteRequest
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.MAX_ATOMIC_OPERATIONS
import maryk.core.query.requests.TransactionCapabilities
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.responses.AtomicFailure
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.AtomicResponse
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.ValuesResponse

internal class TransactionScopeContext(
    val owner: IsDataStore,
    val transaction: Transaction,
    val parent: TransactionScopeContext?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransactionScopeContext>
}

suspend fun currentTransaction(store: IsDataStore): Transaction? {
    var scope = currentCoroutineContext()[TransactionScopeContext]
    while (scope != null) {
        if (scope.owner === store) return scope.transaction
        scope = scope.parent
    }
    return null
}

private class TransactionCommitReplay(val request: TransactionRequest) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TransactionCommitReplay>
}

/** Identifies the exact retained request being retried by a transaction with an uncertain commit. */
suspend fun isTransactionCommitReplay(request: TransactionRequest): Boolean =
    currentCoroutineContext()[TransactionCommitReplay]?.request === request

interface TransactionalDataStore {
    val transactionCapabilities: TransactionCapabilities?
    suspend fun executeTransaction(request: TransactionRequest): TransactionResponse
}

/** Confirms an existing commit receipt without executing the transaction journal. */
interface TransactionReceiptDataStore {
    /** Stable for the datastore and its physical backups. Portable restore starts a separate lineage. */
    val transactionReceiptStoreId: String?

    /** Records the accepting server generation atomically with a new receipt. */
    suspend fun executeTransactionWithReceiptOrigin(request: TransactionRequest, origin: Uuid): TransactionResponse

    suspend fun readTransactionReceipt(request: TransactionRequest, origin: Uuid? = null): TransactionResponse
}

const val TRANSACTION_RECEIPT_STORE_ID_KEY = "maryk.storage/receipt-store-id"

fun transactionReceiptOriginKey(transactionId: String) =
    "maryk.storage/receipt-origin/".encodeToByteArray() + transactionId.encodeToByteArray()

fun transactionReceiptUnavailable() =
    TransactionResponse(TransactionStatus.OutcomeUnknown, message = "No matching committed transaction receipt is available")

val IsDataStore.transactionCapabilities: TransactionCapabilities?
    get() = (this as? TransactionalDataStore)?.transactionCapabilities

suspend fun IsDataStore.executeTransaction(request: TransactionRequest): TransactionResponse =
    (this as? TransactionalDataStore)?.takeIf { it.transactionCapabilities != null }?.executeTransaction(request)
        ?: TransactionResponse(TransactionStatus.Unsupported, message = "This datastore does not support transactions")

class TransactionCancellationException(val transaction: Transaction, override val cause: Throwable) :
    CancellationException("Commit was submitted. Resolve the retained transaction to confirm its outcome.")

class TransactionException(val response: TransactionResponse) : RequestException(response.message ?: "Transaction ${response.status}: ${response.failure}; ${response.responses}")

enum class TransactionState { Active, Committed, RolledBack, Aborted, OutcomeUnknown, Expired }

/** The response describes the private staged view, including transaction-local versions. */
data class TransactionStep<RP : IsResponse>(val response: RP, val transactionId: String, val provisional: Boolean = true)
data class TransactionResult<T>(val value: T?, val commit: TransactionResponse, val transaction: Transaction)

/** Identifies one mutation response in one attempt. Only the originating transaction can resolve it. */
class StagedMutation<RP : IsResponse> internal constructor(internal val position: Int)

/** Retrieve the confirmed response when the callback returned a single tracked mutation. */
suspend fun <RP : IsResponse> TransactionResult<StagedMutation<RP>>.committed(): RP {
    if (commit.status != TransactionStatus.Committed) throw TransactionException(commit)
    return transaction.committed(checkNotNull(value) { "Transaction callback did not return a mutation" })
}

class TransactionSavepoint internal constructor(internal val owner: Any, internal val ordinal: Long, internal val position: Int) {
    internal var usage = TransactionUsage()
}

internal data class TransactionUsage(
    // One response per write request, even for check-only changes and multi-record writes.
    val writeRequests: Int = 0,
    val stagedMutations: Long = 0,
    val commitBytes: Long? = null,
    // A homogeneous staged journal cannot contain conflicting definitions for one model name.
    val singleStageModel: IsRootDataModel? = null,
    val stagedKeys: Long = 0,
    val stagedRows: Long = 0,
    val committedOperations: Int = 0,
    val committedKeys: Long = 0,
    val committedRows: Long = 0,
)

/** An owned, sequential transaction. No backend resources are retained while user code suspends. */
class Transaction internal constructor(
    private val store: IsDataStore,
    val id: String,
    opened: TransactionResponse?,
    private val capabilities: TransactionCapabilities,
    val readOnly: Boolean,
    private val directCommit: TransactionRequest? = null,
) {
    init {
        if (directCommit == null) require(opened?.revision != null && opened.version != null)
        else require(opened == null && !readOnly && directCommit.transactionId == id &&
            directCommit.initialStateChecks && directCommit.commit)
    }

    private val lock = Mutex()
    private val started = TimeSource.Monotonic.markNow()
    private val journal = mutableListOf<IsStoreRequest<*, *>>()
    private var tracked: MutableMap<Int, StagedMutation<*>>? = null
    private var usage = TransactionUsage()
    private val savepoints = mutableListOf<TransactionSavepoint>()
    private var savepointOrdinal = 0L
    private var committedRequest: TransactionRequest? = null
    var state: TransactionState = TransactionState.Active
        private set
    private val openingRevision = opened?.revision
    /** One-shot atomic commits have no preview or provisional version and expose zero. */
    val stagingVersion: ULong = opened?.version ?: 0uL
    val operationCount: Int get() = directCommit?.requests?.size ?: (journal.size + usage.committedOperations)
    internal val directCommitBytes = directCommit?.let { codecFor(it).transactionRequestBytes(it) }
    private var lastCommit: TransactionResponse? = null
    private var lastAbort: TransactionResponse? = null

    private fun codecFor(request: TransactionRequest): AtomicReceiptCodec {
        // Resolve just the member roots, preserving the caller's typed definitions
        // for remote stores. An unregistered name stays unbound and fails on decode.
        val models = mutableMapOf<UInt, IsRootDataModel>()
        for (member in request.requests) {
            val model = member.dataModel
            val name = model.Meta.name
            val id = store.dataModelIdsByString[name] ?: continue
            if (models.getOrPut(id) { model } !== model) {
                throw RequestException("Transaction model '$name' uses different definitions")
            }
        }
        return AtomicReceiptCodec(models)
    }

    private fun snapshot(request: TransactionRequest, maximumBytes: Int = MAX_ATOMIC_BYTES): TransactionRequest =
        codecFor(request).snapshotTransactionRequest(request, maximumBytes)

    private fun normalize(requests: List<IsStoreRequest<*, *>>): TransactionRequest = try {
        snapshot(TransactionRequest(id, requests, readOnly = readOnly))
    } catch (limit: AtomicRequestLimitException) {
        throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
            failure = AtomicFailure(AtomicFailureCode.LimitExceeded, limit.limit, limit.maximum.toULong(), limit.actual.toULong())))
    } catch (abort: AtomicAbort) {
        throw TransactionException(abort.response.asTransactionResponse())
    }

    /** Check scope state and lifetime without reading or changing its journal. */
    suspend fun ensureActive() = lock.withLock { active() }

    private fun active() {
        if (state != TransactionState.Active) throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
            message = "Transaction is $state", failure = AtomicFailure(AtomicFailureCode.InvalidState)))
        if (started.elapsedNow().inWholeMilliseconds >= capabilities.maxLifetimeMillis.toLong()) {
            state = TransactionState.Expired
            throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
                message = "Transaction expired", failure = AtomicFailure(AtomicFailureCode.Expired)))
        }
    }

    private val requestByteLimit get() = minOf(capabilities.storage.maxRequestBytes, MAX_ATOMIC_BYTES.toUInt()).toInt()

    private fun request(commit: Boolean): TransactionRequest = try {
        val request = TransactionRequest(id, journal.toList(), openingRevision, stagingVersion, commit, readOnly = readOnly)
        requireBudget("mutations", capabilities.storage.maxMutations.toLong(), request.mutationCount.toLong())
        requireBudget("readKeys", capabilities.maxReadKeys.toLong(), request.readKeyCount.toLong() + usage.committedKeys)
        snapshot(request, requestByteLimit)
    } catch (limit: AtomicRequestLimitException) {
        throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
            failure = AtomicFailure(AtomicFailureCode.LimitExceeded, limit.limit, limit.maximum.toULong(), limit.actual.toULong())))
    } catch (abort: AtomicAbort) {
        throw TransactionException(abort.response.asTransactionResponse())
    }

    private fun validatePreview(request: TransactionRequest, response: TransactionResponse, otherRows: Long): Long {
        if (response.status != TransactionStatus.Staged) throw TransactionException(response)
        try {
            CommittedResponseShape(request.requests).validatePreview(request, response)
        } catch (error: RequestException) {
            throw TransactionException(TransactionResponse(TransactionStatus.Aborted, message = error.message,
                failure = AtomicFailure(AtomicFailureCode.InvalidState)))
        }
        val rows = response.responses.sumOf { (it as? ValuesResponse<*>)?.values?.size?.toLong() ?: 0 }
        requireBudget("readRows", capabilities.maxReadRows.toLong(), rows + otherRows)
        val maximum = capabilities.storage.maxResponseBytes
        if (maximum < MAX_ATOMIC_BYTES.toUInt()) {
            val bytes = AtomicReceiptCodec(store.dataModelsById).transactionResponseBytes(response)
            requireBudget("responseBytes", maximum.toLong(), bytes.toLong())
        }
        return rows
    }

    private fun requireBudget(limit: String, maximum: Long, actual: Long) {
        if (actual > maximum) throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
            failure = AtomicFailure(AtomicFailureCode.LimitExceeded, limit, maximum.toULong(), actual.toULong())))
    }

    /**
     * Preview one committed fetch under the opening revision without applying staged mutations.
     * A read-only scope can also fetch current rows because it has no private writes.
     * The read shares the scope's limits and savepoints. Commit validates the same opening
     * revision, so it does not need to replay this committed observation.
     */
    suspend fun <DM : IsRootDataModel, RP : ValuesResponse<DM>> executeCommittedRead(request: IsFetchRequest<DM, RP>): RP {
        require(readOnly || request.toVersion != null) { "Committed reads in a writable transaction require a version boundary" }
        val preview = try {
            snapshot(TransactionRequest(id, listOf(request), openingRevision, stagingVersion, readOnly = true), requestByteLimit)
        } catch (limit: AtomicRequestLimitException) {
            throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
                failure = AtomicFailure(AtomicFailureCode.LimitExceeded, limit.limit, limit.maximum.toULong(), limit.actual.toULong())))
        } catch (abort: AtomicAbort) {
            throw TransactionException(abort.response.asTransactionResponse())
        }
        return lock.withLock {
            active()
            requireBudget("operations", capabilities.maxOperations.toLong(), operationCount.toLong() + 1)
            try {
                val keys = preview.readKeyCount.toLong() + usage.committedKeys
                requireBudget("readKeys", capabilities.maxReadKeys.toLong(), keys + usage.stagedKeys)
                val response = store.executeTransaction(preview)
                val rows = validatePreview(preview, response, usage.stagedRows + usage.committedRows)
                @Suppress("UNCHECKED_CAST")
                val values = response.responses.single() as RP
                currentCoroutineContext().ensureActive()
                usage = usage.copy(
                    committedOperations = usage.committedOperations + 1,
                    committedKeys = keys,
                    committedRows = usage.committedRows + rows,
                )
                values
            } catch (error: CancellationException) {
                // This preview submits no mutation and has not consumed any local allowance.
                throw error
            } catch (error: Throwable) {
                state = TransactionState.Aborted
                if (error is TransactionException) lastAbort = error.response
                throw error
            }
        }
    }

    suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): TransactionStep<RP> {
        val response = executeBatch(listOf(request))
        @Suppress("UNCHECKED_CAST")
        return TransactionStep(response.responses.single() as RP, id)
    }

    /**
     * Measure the current journal plus a proposed batch without previewing it or changing
     * savepoints, receipts, budgets or state. Set [commit] to false for preview bytes.
     * An Add without an explicit key is normalized as it would be on submission.
     */
    suspend fun encodedRequestSize(
        additionalRequests: List<IsStoreRequest<*, *>> = emptyList(),
        commit: Boolean = true,
    ): EncodedRequestSize {
        val additions = if (additionalRequests.isEmpty()) emptyList() else {
            // Own operands before waiting behind a preview. An oversized batch cannot be
            // snapshotted by the bounded codec, but its length can still be measured.
            val batch = TransactionRequest(id, additionalRequests.map { it.snapshotMutationInput().snapshotQueryInput() },
                readOnly = readOnly)
            val codec = codecFor(batch)
            if (codec.transactionRequestBytes(batch) in 0..MAX_ATOMIC_BYTES) codec.snapshotTransactionRequest(batch).requests
            else batch.requests
        }
        return lock.withLock {
            check(state == TransactionState.Active) { "Transaction is $state" }
            // Staging already measured this exact commit envelope. Keep the full journal checks
            // for proposed additions, previews, mixed definitions and version overflow.
            val cached = usage.commitBytes
            if (commit && additions.isEmpty() && cached != null && usage.singleStageModel != null &&
                stagingVersion <= ULong.MAX_VALUE - journal.size.toULong()
            ) {
                return@withLock EncodedRequestSize(cached.toInt(), requestByteLimit)
            }
            val request = TransactionRequest(id, journal + additions, openingRevision, stagingVersion, commit, readOnly = readOnly)
            EncodedRequestSize(codecFor(request).transactionRequestBytes(request), requestByteLimit)
        }
    }

    /** Measure the same check-only and mutation members that [executeAtomic] would append. */
    suspend fun encodedRequestSize(request: AtomicRequest, commit: Boolean = true): EncodedRequestSize =
        encodedRequestSize(atomicMembers(request), commit)

    private fun commitBytes(members: List<IsStoreRequest<*, *>>): Long {
        val commit = TransactionRequest(id, members, openingRevision, stagingVersion, commit = true, readOnly = readOnly)
        return codecFor(commit).transactionRequestBytes(commit).toLong()
    }

    /**
     * Append a write or check without a round trip or provisional response. The next
     * [execute], [executeBatch] or [commit] validates the whole journal in order.
     * Use [execute] when the next operation depends on the result of this write.
     */
    suspend fun stage(request: IsStoreRequest<*, *>) = appendStage(request) { }

    /** Like [stage], but keep a typed handle for the final Add, Change or Delete response. */
    suspend fun <RP : IsResponse> stageTracked(request: IsStoreRequest<*, RP>): StagedMutation<RP> =
        appendStage(request) { position ->
            val handles = tracked ?: mutableMapOf<Int, StagedMutation<*>>().also { tracked = it }
            StagedMutation<RP>(position).also { handles[position] = it }
        }

    /** Read a confirmed acknowledgement, including after [resolveCommit]. Never returns provisional data. */
    suspend fun <RP : IsResponse> committed(mutation: StagedMutation<RP>): RP = lock.withLock {
        require(tracked?.get(mutation.position) === mutation) { "Mutation is not active in this transaction" }
        check(state == TransactionState.Committed) { "Transaction is $state" }
        // resolveLocked verified every response against the normalized mutation journal.
        @Suppress("UNCHECKED_CAST")
        (checkNotNull(lastCommit).responses[mutation.position] as RP)
    }

    private suspend inline fun <T> appendStage(request: IsStoreRequest<*, *>, added: (Int) -> T): T {
        if (request !is AddRequest<*> && request !is ChangeRequest<*> && request !is DeleteRequest<*>) {
            throw RequestException("stage supports Add, Change and Delete. Use execute to read results.")
        }
        // Freeze the caller's operands before waiting behind an in-flight preview.
        return appendSnapshot(normalize(listOf(request)), null, added)
    }

    /** Only for a frozen, single write owned by the stream collector. */
    internal suspend fun stagePrepared(write: PreparedWrite) =
        appendSnapshot(write.member, write.bytes) { }

    private suspend inline fun <T> appendSnapshot(member: TransactionRequest, memberBytes: Int?, added: (Int) -> T): T {
        return lock.withLock {
            active()
            requireBudget("operations", capabilities.maxOperations.toLong(), operationCount.toLong() + 1)
            val mutations = usage.stagedMutations + member.mutationCount.toLong()
            requireBudget("mutations", minOf(MAX_ATOMIC_OPERATIONS, capabilities.storage.maxMutations).toLong(), mutations)
            val keys = usage.stagedKeys + member.readKeyCount.toLong()
            requireBudget("readKeys", capabilities.maxReadKeys.toLong(), keys + usage.committedKeys)
            // Each request is an unpacked repeated protobuf field. Count the fixed
            // envelope once, remeasuring a prefix only when switching from an eager
            // preview. The actual submit still enforces the full encoded size.
            val bytes = if (journal.isEmpty()) commitBytes(member.requests)
                else (usage.commitBytes ?: commitBytes(journal)) + (memberBytes ?: codecFor(member).transactionMemberBytes(member))
            requireBudget("requestBytes", requestByteLimit.toLong(), bytes)
            currentCoroutineContext().ensureActive()
            val normalized = member.requests.single()
            val singleModel = normalized.dataModel.takeIf { journal.isEmpty() || usage.singleStageModel === it }
            journal += normalized
            val position = usage.writeRequests
            usage = usage.copy(writeRequests = position + 1, stagedMutations = mutations, stagedKeys = keys,
                commitBytes = bytes, singleStageModel = singleModel)
            added(position)
        }
    }

    /** Stage a bounded group without replaying its intermediate prefixes. */
    suspend fun executeBatch(requests: List<IsStoreRequest<*, *>>): TransactionResponse {
        // A previous preview may hold the lock across I/O. Own all operands before waiting.
        val normalized = normalize(requests).requests
        return lock.withLock {
            active()
            currentCoroutineContext().ensureActive()
            val count = operationCount + normalized.size
            if (count.toUInt() > capabilities.maxOperations) throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
                failure = AtomicFailure(AtomicFailureCode.LimitExceeded, "operations", capabilities.maxOperations.toULong(), count.toULong())))
            val previousSize = journal.size
            journal.addAll(normalized)
            try {
                val preview = request(false)
                val response = store.executeTransaction(preview)
                val rows = validatePreview(preview, response, usage.committedRows)
                currentCoroutineContext().ensureActive()
                usage = usage.copy(writeRequests = usage.writeRequests + normalized.count { it !is IsFetchRequest<*, *> },
                    stagedMutations = preview.mutationCount.toLong(), commitBytes = null, singleStageModel = null,
                    stagedKeys = preview.readKeyCount.toLong(), stagedRows = rows)
                response.copy(responses = response.responses.takeLast(normalized.size))
            } catch (error: CancellationException) {
                // A preview never publishes. Forget only this unacknowledged addition.
                while (journal.size > previousSize) journal.removeAt(journal.lastIndex)
                throw error
            } catch (error: Throwable) {
                state = TransactionState.Aborted
                if (error is TransactionException) lastAbort = error.response
                throw error
            }
        }
    }

    private fun atomicMembers(request: AtomicRequest): List<IsStoreRequest<*, *>> {
        val conditions = request.requests.mapNotNull { member ->
            when (member) {
                is ChangeRequest<*> -> member.objects.single().let { obj ->
                    if (obj.lastVersion != null || obj.changes.any { it is Check }) member.dataModel.change(
                        obj.key.change(*obj.changes.filterIsInstance<Check>().toTypedArray(), lastVersion = obj.lastVersion),
                    ) else null
                }
                is DeleteRequest<*> -> member.lastVersion?.let {
                    member.dataModel.change(member.keys.single().change(lastVersion = it))
                }
                else -> null
            }
        }
        val mutations = request.requests.map { member ->
            when (member) {
                is ChangeRequest<*> -> member.objects.single().let { obj ->
                    member.dataModel.change(obj.key.change(*obj.changes.filterNot { it is Check }.toTypedArray()))
                }
                is DeleteRequest<*> -> member.dataModel.delete(member.keys.single())
                else -> member
            }
        }
        return request.guards + conditions + mutations
    }

    suspend fun executeAtomic(request: AtomicRequest): AtomicResponse {
        val response = executeBatch(atomicMembers(request))
        return AtomicResponse(AtomicStatus.Staged, response.responses.takeLast(request.requests.size))
    }

    suspend fun savepoint(): TransactionSavepoint = lock.withLock {
        active()
        if (savepoints.size.toUInt() >= capabilities.maxSavepoints) throw TransactionException(TransactionResponse(TransactionStatus.Aborted,
            failure = AtomicFailure(AtomicFailureCode.LimitExceeded, "savepoints", capabilities.maxSavepoints.toULong(), savepoints.size.toULong() + 1u)))
        TransactionSavepoint(this, ++savepointOrdinal, journal.size).also {
            it.usage = usage
            savepoints += it
        }
    }

    suspend fun rollbackTo(savepoint: TransactionSavepoint) = lock.withLock {
        rollbackToLocked(savepoint, release = false)
    }

    private fun rollbackToLocked(savepoint: TransactionSavepoint, release: Boolean) {
        require(savepoint.owner === this && savepoint in savepoints) { "Savepoint is not active in this transaction" }
        if (state == TransactionState.Aborted && lastAbort?.failure?.code in setOf(AtomicFailureCode.ValidationFailed, AtomicFailureCode.LimitExceeded)) {
            state = TransactionState.Active
            lastAbort = null
        }
        active()
        while (journal.size > savepoint.position) journal.removeAt(journal.lastIndex)
        usage = savepoint.usage
        tracked?.keys?.removeAll { it >= usage.writeRequests }
        savepoints.removeAll { it.ordinal > savepoint.ordinal || (release && it === savepoint) }
    }

    suspend fun release(savepoint: TransactionSavepoint) = lock.withLock {
        active()
        require(savepoint.owner === this && savepoint in savepoints) { "Savepoint is not active in this transaction" }
        savepoints.removeAll { it.ordinal >= savepoint.ordinal }
    }

    suspend fun <T> savepoint(block: suspend (Transaction) -> T): T {
        val point = savepoint()
        var callbackFailure: Throwable? = null
        return try {
            val value = coroutineScope {
                try {
                    block(this@Transaction)
                } catch (error: Throwable) {
                    callbackFailure = error
                    throw error
                }
            }
            currentCoroutineContext().ensureActive()
            release(point)
            value
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                lock.withLock {
                    // An outer rollback can already have discarded this scope.
                    if (point in savepoints && (state == TransactionState.Active || state == TransactionState.Aborted &&
                            lastAbort?.failure?.code in setOf(AtomicFailureCode.ValidationFailed, AtomicFailureCode.LimitExceeded))) {
                        rollbackToLocked(point, release = true)
                    }
                }
            }
            // Coroutine stack-trace recovery may copy the exception at the scope
            // boundary. Preserve the callback's instance without hiding a child failure.
            val original = callbackFailure
            if (original != null && error.cause === original && error::class == original::class) throw original
            throw error
        }
    }

    suspend fun commit(): TransactionResponse = lock.withLock {
        if (state == TransactionState.Committed) return@withLock requireNotNull(lastCommit)
        if (state == TransactionState.OutcomeUnknown) return@withLock resolveLocked(replay = true)
        active()
        val prepared = directCommit?.also {
            requireBudget("requestBytes", requestByteLimit.toLong(), requireNotNull(directCommitBytes).toLong())
        } ?: request(true)
        // Neither an uncontended mutex nor request encoding has to suspend.
        currentCoroutineContext().ensureActive()
        committedRequest = prepared
        state = TransactionState.OutcomeUnknown
        resolveLocked(replay = false)
    }

    private suspend fun resolveLocked(replay: Boolean): TransactionResponse {
        if (replay) currentCoroutineContext().ensureActive()
        val request = requireNotNull(committedRequest)
        val response = try {
            val reply = if (replay) withContext(TransactionCommitReplay(request)) { store.executeTransaction(request) }
            else store.executeTransaction(request)
            // After submission a malformed acknowledgement cannot prove either commit or rollback.
            if (reply.status == TransactionStatus.Staged) throw RequestException("Commit returned a preview")
            if (reply.status == TransactionStatus.Committed) CommittedResponseShape(request.requests).validate(reply.responses)
            reply
        }
        catch (error: CancellationException) { throw error }
        catch (error: Throwable) {
            error.rethrowIfFatal()
            TransactionResponse(TransactionStatus.OutcomeUnknown, message = error.message)
        }
        lastCommit = response
        state = when (response.status) {
            TransactionStatus.Committed -> TransactionState.Committed
            TransactionStatus.OutcomeUnknown -> TransactionState.OutcomeUnknown
            else -> TransactionState.Aborted
        }
        return response
    }

    suspend fun resolveCommit(): TransactionResponse = lock.withLock {
        if (state == TransactionState.Committed) requireNotNull(lastCommit)
        else {
            check(state == TransactionState.OutcomeUnknown) { "Commit is not uncertain" }
            resolveLocked(replay = true)
        }
    }

    suspend fun rollback() = lock.withLock {
        check(state != TransactionState.Committed && state != TransactionState.OutcomeUnknown) { "A submitted commit cannot be rolled back" }
        journal.clear()
        tracked?.clear()
        usage = TransactionUsage()
        savepoints.clear()
        state = TransactionState.RolledBack
    }
}

suspend fun IsDataStore.beginTransaction(id: String = Uuid.random().toString(), readOnly: Boolean = false): Transaction {
    check(currentTransaction(this) == null) { "Use a savepoint for nested transaction scopes" }
    val capabilities = transactionCapabilities ?: throw TransactionException(TransactionResponse(TransactionStatus.Unsupported))
    val response = executeTransaction(TransactionRequest(id, readOnly = readOnly))
    if (response.status != TransactionStatus.Staged) throw TransactionException(response)
    if (response.revision == null || response.version == null) {
        throw TransactionException(TransactionResponse(
            TransactionStatus.Aborted,
            message = "Transaction opening did not supply a revision and staging version",
            failure = AtomicFailure(AtomicFailureCode.InvalidState),
        ))
    }
    return Transaction(this, id, response, capabilities, readOnly)
}

suspend fun <T> IsDataStore.transaction(readOnly: Boolean = false, block: suspend (Transaction) -> T): TransactionResult<T> =
    runTransaction(beginTransaction(readOnly = readOnly), block)

private suspend fun <T> IsDataStore.runTransaction(tx: Transaction, block: suspend (Transaction) -> T): TransactionResult<T> {
    return try {
        val parent = currentCoroutineContext()[TransactionScopeContext]
        val completed = withContext(DISPATCHER + TransactionScopeContext(this, tx, parent)) {
            // Timeout can win delivery even after the backend has confirmed publication.
            // Retain a completed decision independently of the timeout's return value.
            var result: TransactionResult<T>? = null
            withTimeoutOrNull(transactionCapabilities!!.maxLifetimeMillis.toLong()) {
                val value = coroutineScope { block(tx) }
                val commit = tx.commit()
                result = TransactionResult(if (commit.status == TransactionStatus.Committed) value else null, commit, tx)
            }
            result
        }
        if (completed != null) completed else if (tx.state == TransactionState.Committed) {
            // The callback committed explicitly before running out of time.
            TransactionResult(null, tx.resolveCommit(), tx)
        } else {
            val uncertain = tx.state == TransactionState.OutcomeUnknown
            if (!uncertain) tx.rollback()
            TransactionResult(null, TransactionResponse(
                if (uncertain) TransactionStatus.OutcomeUnknown else TransactionStatus.Aborted,
                message = "Transaction deadline exceeded", failure = AtomicFailure(AtomicFailureCode.Expired),
            ), tx)
        }
    } catch (error: Throwable) {
        if (tx.state == TransactionState.Active || tx.state == TransactionState.Aborted || tx.state == TransactionState.Expired) {
            withContext(NonCancellable) { tx.rollback() }
        }
        if (error is CancellationException && (tx.state == TransactionState.OutcomeUnknown || tx.state == TransactionState.Committed)) {
            throw TransactionCancellationException(tx, error)
        }
        throw error
    }
}

private fun TransactionResponse.isRetryableConflict() =
    status == TransactionStatus.Aborted && failure?.code == AtomicFailureCode.Conflict

/** Explicitly reruns the whole callback on a conflict, at most three attempts. Keep external effects outside this callback. */
suspend fun <T> IsDataStore.transactionWithRetry(readOnly: Boolean = false, block: suspend (Transaction) -> T): TransactionResult<T> =
    retryTransaction({ beginTransaction(readOnly = readOnly) }, {}, block)

internal suspend fun <T> IsDataStore.retryTransaction(
    open: suspend () -> Transaction,
    onRetry: () -> Unit,
    block: suspend (Transaction) -> T,
): TransactionResult<T> {
    repeat(3) { attempt ->
        var current: Transaction? = null
        try {
            val result = runTransaction(open()) { tx ->
                current = tx
                block(tx)
            }
            if (!result.commit.isRetryableConflict() || attempt == 2) return result
        } catch (error: TransactionException) {
            // A conflict from later work inside the callback says nothing about
            // an explicit commit that already succeeded or is still uncertain.
            if (current?.state == TransactionState.Committed || current?.state == TransactionState.OutcomeUnknown ||
                !error.response.isRetryableConflict() || attempt == 2
            ) throw error
        }
        delay(25L shl attempt)
        onRetry()
    }
    error("Retry loop exhausted")
}
