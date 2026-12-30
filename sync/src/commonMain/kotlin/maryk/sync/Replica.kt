package maryk.sync

import maryk.serialization.PayloadCodec

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import maryk.Issue
import maryk.service.AccessDenied
import maryk.database.*

@Serializable
private data class WireIssue(val path: String, val code: String)

private object IssueSerializer : KSerializer<Issue> {
    private val wire = WireIssue.serializer()
    override val descriptor = wire.descriptor
    override fun serialize(encoder: Encoder, value: Issue) =
        wire.serialize(encoder, WireIssue(value.path, value.code))

    override fun deserialize(decoder: Decoder) = wire.deserialize(decoder).let { Issue(it.path, it.code) }
}

@Serializable sealed interface Outcome {
    @Serializable data class Processed(val commit: Commit) : Outcome
    @Serializable data class Rejected(val issues: List<@Serializable(with = IssueSerializer::class) Issue>) : Outcome
}

/** One endpoint and one local document belong to the same account, dataset and model. */
interface Endpoint<T : Any> {
    fun submit(write: Write<T>): Outcome
    fun changes(after: Cursor): List<Record<T>>
}

@Serializable
private data class Snapshot(val revision: Revision, val payload: String)

@Serializable
private data class State(
    val rows: Map<String, Snapshot> = emptyMap(),
    val pending: List<Entry> = emptyList(),
    val cursor: Cursor = Cursor.Start,
    val locked: Boolean = false
)

/** Single-owner device replica. A lost reply leaves the exact original submission queued. */
class Replica<T : Any>(
    private val mapping: PayloadCodec<T>,
    private val document: Document,
    private val mayRead: () -> Boolean = { true },
    private val mayWrite: () -> Boolean = { true }
) {
    // A reply from an exchange that began before a lock cannot reopen this replica.
    private var accessEpoch = 0L
    private var bytes = document.read()
    private var state = bytes?.let { Json.decodeFromString<State>(it) } ?: State()

    private fun persist(next: State) {
        if (next == state) return
        val encoded = Json.encodeToString(next)
        check(document.compareAndSet(bytes, encoded)) { "Another replica owns this document" }
        bytes = encoded
        state = next
    }

    private fun Entry.asWrite() = Write(requestId, Key(key), expectedRevision, mapping.unpack(payload))

    private fun visible(): State {
        if (!mayRead()) lock()
        if (state.locked) throw AccessDenied()
        return state
    }

    private fun requireReader(epoch: Long) {
        if (epoch != accessEpoch || !mayRead()) throw AccessDenied()
    }

    fun lock() {
        accessEpoch++
        if (!state.locked) persist(state.copy(locked = true))
    }

    val locked get() = state.locked
    val cursor get() = visible().cursor
    val pendingCount get() = visible().pending.size
    fun isPending(key: Key<T>) = visible().pending.any { it.key == key.value }
    val pending get() = visible().pending.map { it.asWrite() }

    fun records(): List<Record<T>> = visible().rows.keys.map { checkNotNull(confirmed(Key(it))) }
        .sortedByDescending { it.revision.value }

    fun confirmed(key: Key<T>) = visible().rows[key.value]?.let { Record(key, it.revision, mapping.unpack(it.payload)) }

    fun enqueue(write: Write<T>) {
        val current = visible()
        if (!mayWrite()) throw AccessDenied()
        require(current.pending.none { it.key == write.key.value || it.requestId == write.requestId })
        persist(current.copy(pending = current.pending + mapping.pack(write)))
    }

    /** Explicit discard after review. Never silently overwrite a pending correction. */
    fun discard(requestId: RequestId) {
        val current = visible()
        if (!mayWrite()) throw AccessDenied()
        persist(current.copy(pending = current.pending.filterNot { it.requestId == requestId }))
    }

    /**
     * A reader can refresh confirmed rows while drafts wait for write permission. Only submitted
     * drafts have outcomes. A denied remote call or loss of history access still locks the replica.
     */
    fun sync(endpoint: Endpoint<T>): Map<RequestId, Outcome> = try {
        exchange(endpoint::submit, endpoint::changes)
    } catch (denied: AccessDenied) {
        lock()
        throw denied
    }

    suspend fun synchronize(submit: suspend (Write<T>) -> Outcome, changes: suspend (Cursor) -> List<Record<T>>): Map<RequestId, Outcome> = try {
        exchange({ submit(it) }, { changes(it) })
    } catch (denied: AccessDenied) {
        lock()
        throw denied
    }

    private inline fun exchange(submit: (Write<T>) -> Outcome, changes: (Cursor) -> List<Record<T>>): Map<RequestId, Outcome> {
        val epoch = accessEpoch
        val queued = state.pending
        val results = mutableMapOf<RequestId, Outcome>()
        for (entry in queued) {
            requireReader(epoch)
            if (!mayWrite()) break
            // A previous submit can suspend while a local editor discards a later draft.
            if (state.pending !== queued && entry !in state.pending) continue
            results[entry.requestId] = submit(entry.asWrite())
        }
        requireReader(epoch)
        val updates = changes(state.cursor)
        requireReader(epoch)
        // A poll with no changes still renews read access. Avoid copying all confirmed
        // rows or touching queued drafts when the server has no work for this device.
        if (updates.isEmpty() && results.isEmpty()) {
            if (state.locked) persist(state.copy(locked = false))
            return results
        }
        var cursor = state.cursor
        val rows = if (updates.isEmpty()) state.rows else state.rows.toMutableMap().apply {
            for (row in updates) {
                check(row.revision.value == cursor.position + 1) { "Gap in stream" }
                this[row.key.value] = Snapshot(row.revision, mapping.packValue(row.value))
                cursor = Cursor(row.revision.value)
            }
        }
        val remaining = state.pending.filter { entry ->
            val commit = (results[entry.requestId] as? Outcome.Processed)?.commit
            // A newer confirmed revision must never rebase an unsent local correction.
            commit !is Commit.Accepted || commit.revision.value > cursor.position ||
                (state.pending !== queued && entry !in queued)
        }
        persist(State(rows, remaining, cursor))
        return results
    }
}
