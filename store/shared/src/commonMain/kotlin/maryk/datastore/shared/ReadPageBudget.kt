package maryk.datastore.shared

import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.TypedValue
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.ScanRequest
import maryk.core.values.Values

const val DEFAULT_READ_PAGE_BYTES = 1_048_576

/** Allow more room for decoded object estimates to amortize cursor and transport costs. */
internal const val RESULT_PAGE_BYTES = 4 * DEFAULT_READ_PAGE_BYTES

/**
 * Soft target for an intermediate page, never a validity limit. Include the crossing row
 * before stopping, so even a single oversized value makes progress. One instance per attempt.
 */
class ReadPageBudget internal constructor(private val target: Int, private val sharedStrings: Boolean = false) {
    constructor() : this(DEFAULT_READ_PAGE_BYTES)

    private var remaining = target.toLong()
    val isFull get() = remaining == 0L

    internal fun reset() { remaining = target.toLong() }

    fun record(bytes: Long): Boolean {
        require(bytes >= 0)
        remaining = (remaining - bytes).coerceAtLeast(0)
        return !isFull
    }

    /** Estimate retained projected values without building a second serialized representation. */
    fun record(row: ValuesWithMetaData<*>): Boolean {
        // The root is always Values. Charge both headers together and avoid probing
        // the root against every supported scalar and primitive array type.
        if (!record(128L + row.key.size)) return false
        for (item in row.values) {
            val value = item.value
            if (value is String) {
                if (!record(if (sharedStrings) 32L else estimatedCacheValueBytes(value))) return false
            } else if (!charge(value, 1)) return false
        }
        return true
    }

    private fun charge(value: Any?, depth: Int): Boolean {
        if (depth > 64) return record(remaining)
        // Memory returns references to immutable resident strings, including nested elements.
        if (sharedStrings && value is String) return record(32L)
        // Stored decimals have bounded precision. Charge the largest representation
        // and its wrappers without formatting the value or ending a page per row.
        if (value is Decimal) return record(128L + DecimalDefinition.MAX_STORAGE_BYTE_SIZE)
        val scalar = estimatedCacheValueBytes(value)
        if (scalar >= 0) return record(scalar)
        if (!record(64L)) return false
        return when (value) {
            is Values<*> -> value.all { charge(it.value, depth + 1) }
            is TypedValue<*, *> -> charge(value.value, depth + 1)
            is Map<*, *> -> value.all { charge(it.key, depth + 1) && charge(it.value, depth + 1) }
            is Collection<*> -> value.all { charge(it, depth + 1) }
            else -> record(remaining)
        }
    }
}

fun ScanRequest<*>.readPageBudget(): ReadPageBudget? =
    if (byteLimitedPages && aggregations == null && limit > 1u) ReadPageBudget(RESULT_PAGE_BYTES) else null
