package maryk.database

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import maryk.Mapping
import maryk.serialization.PayloadCodec
import maryk.read
import maryk.write
import kotlin.jvm.JvmInline

/** Implementations must make a successful write visible as a single replacement. */
interface Document {
    fun read(): String?
    fun compareAndSet(expected: String?, next: String): Boolean
}

/** For deterministic, single-threaded tests. */
class MemoryDocument : Document {
    private var data: String? = null
    override fun read() = data
    override fun compareAndSet(expected: String?, next: String): Boolean {
        if (expected != data) return false
        data = next
        return true
    }
}

@Serializable @JvmInline value class Key<T>(val value: String) {
    init { require(value.isNotBlank()) }
}
@Serializable @JvmInline value class RequestId(val value: String) {
    init { require(value.isNotBlank()) }
}
@Serializable @JvmInline value class Revision(val value: Int) {
    init { require(value >= 0) }
    companion object { val New = Revision(0) }
}
@Serializable @JvmInline value class Cursor(val position: Int) {
    init { require(position >= 0) }
    companion object { val Start = Cursor(0) }
}

@Serializable data class Write<T>(val requestId: RequestId, val key: Key<T>, val expectedRevision: Revision, val value: T)
@Serializable data class Record<T>(val key: Key<T>, val revision: Revision, val value: T)

@Serializable sealed interface Commit {
    @Serializable data class Accepted(val revision: Revision, val replay: Boolean = false) : Commit
    @Serializable data class Conflict(val currentRevision: Revision) : Commit
    @Serializable data object ReusedId : Commit
}

@Serializable
internal data class Entry(val requestId: RequestId, val key: String, val expectedRevision: Revision, val payload: String)

internal fun <T : Any> PayloadCodec<T>.pack(write: Write<T>) =
    Entry(write.requestId, write.key.value, write.expectedRevision, packValue(write.value))

/** One document per authorized stream. Position doubles as immutable record revision. */
class Journal<T : Any>(private val mapping: Mapping<T>, private val document: Document) {
    private fun entries(text: String?): List<Entry> =
        text?.let { Json.decodeFromString<List<Entry>>(it) }.orEmpty()

    fun append(write: Write<T>): Commit {
        val candidate = mapping.pack(write)
        while (true) {
            val previous = document.read()
            val log = entries(previous)
            val index = log.indexOfFirst { it.requestId == write.requestId }
            if (index >= 0) {
                val receipt = log[index]
                // Normalize numeric spelling across JVM and JS before comparing payloads.
                val normalized = mapping.model.read(receipt.payload).write()
                return if (receipt.copy(payload = normalized) == candidate) {
                    Commit.Accepted(Revision(index + 1), replay = true)
                } else Commit.ReusedId
            }
            val current = Revision(log.indexOfLast { it.key == write.key.value } + 1)
            if (current != write.expectedRevision) return Commit.Conflict(current)
            if (document.compareAndSet(previous, Json.encodeToString(log + candidate))) {
                return Commit.Accepted(Revision(log.size + 1))
            }
        }
    }

    fun changes(after: Cursor): List<Record<T>> {
        val log = entries(document.read())
        require(after.position in 0..log.size) { "Cursor outside journal" }
        return log.drop(after.position).mapIndexed { offset, entry ->
            Record(Key(entry.key), Revision(after.position + offset + 1), mapping.unpack(entry.payload))
        }
    }
}
