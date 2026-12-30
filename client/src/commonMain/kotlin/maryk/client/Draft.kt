package maryk.client

import maryk.*
import maryk.database.Record
import maryk.database.Write
import maryk.database.RequestId

/** Only a draft remembers the original revision. The application owns the final decision. */
class Draft<T : Any>(
    private val mapping: Mapping<T>,
    private val original: Record<T>,
    private val validate: (T) -> List<Issue> = { emptyList() }
) {
    var value: T = original.value
    val issues: List<Issue> get() = try {
        mapping.encode(value)
        validate(value)
    } catch (error: InvalidRecord) {
        error.issues
    }

    val changedFields: Set<String> get() = mapping.encode(original.value).diff(mapping.encode(value))

    fun conflictsWith(current: Record<T>): Set<String> {
        require(current.key == original.key)
        val remote = mapping.encode(current.value)
        val incoming = mapping.encode(original.value).diff(remote)
        return changedFields.intersect(incoming).intersect(remote.diff(mapping.encode(value)))
    }

    fun request(requestId: RequestId): Write<T> {
        val errors = issues
        if (errors.isNotEmpty()) throw InvalidRecord(errors)
        return Write(requestId, original.key, original.revision, value)
    }
}
