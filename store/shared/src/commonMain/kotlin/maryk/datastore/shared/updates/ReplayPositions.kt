package maryk.datastore.shared.updates

import kotlin.jvm.JvmInline

/** The revision announced for a query view, including an empty view. */
@JvmInline
value class QueryCheckpoint(val value: ULong) {
    fun advanceTo(revision: QueryCheckpoint) = QueryCheckpoint(maxOf(value, revision.value))

    companion object {
        internal fun forResponse(observed: RecordRevision, fromVersion: ULong, toVersion: ULong?): QueryCheckpoint {
            val previous = if (fromVersion == 0uL) 0uL else fromVersion - 1uL
            return QueryCheckpoint(minOf(toVersion ?: ULong.MAX_VALUE, maxOf(observed.value, previous)))
        }
    }
}

@JvmInline
internal value class RecordRevision(val value: ULong)

@JvmInline
internal value class LocalEmissionPosition(val value: Long) : Comparable<LocalEmissionPosition> {
    override fun compareTo(other: LocalEmissionPosition) = value.compareTo(other.value)
}

@JvmInline
internal value class FoundationDbCommitPosition(val value: Long) : Comparable<FoundationDbCommitPosition> {
    override fun compareTo(other: FoundationDbCommitPosition) = value.compareTo(other.value)
}
