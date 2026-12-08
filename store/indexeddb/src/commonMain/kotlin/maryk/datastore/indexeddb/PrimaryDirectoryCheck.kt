package maryk.datastore.indexeddb

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.properties.types.Bytes
import maryk.datastore.indexeddb.processors.keyPrefixUpperBound
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart

/** Find primary rows outside the prefixes covered by the ordered, validated directory. */
internal class PrimaryDirectoryCheck(
    private val store: IndexedDbByteStore,
    modelId: UInt,
    keySize: Int,
) {
    private val table = "t:$modelId"
    private val changeLog = "c:$modelId"
    private val primary = listOf(table, changeLog)
    private val lengthPrefix = keySize.toVarBytes()
    private val ownerEnd = lengthPrefix.size + keySize
    private val gaps = ArrayList<IndexedDbKeyProbe>(32)
    private var nextEnd = keyPrefixUpperBound(lengthPrefix)

    /** Directory keys arrive in descending order, alongside the retained snapshots. */
    suspend fun includeDirectoryKey(key: ByteArray) {
        val prefix = createObjectRowKeyPrefix(key)
        keyPrefixUpperBound(prefix)?.let { addGap(it, nextEnd) }
        nextEnd = prefix
    }

    suspend fun finish() {
        addGap(lengthPrefix, nextEnd)
        verifyGaps()
    }

    private suspend fun addGap(start: ByteArray, end: ByteArray?) {
        if (end != null && start >= end) return
        gaps += IndexedDbKeyProbe(start, end)
        if (gaps.size == 32) verifyGaps()
    }

    private suspend fun verifyGaps() {
        if (gaps.isEmpty()) return
        val present = store.probeKeys(primary, gaps)
        val context = currentCoroutineContext()
        for ((index, found) in present.withIndex()) {
            if (!found) continue
            val gap = gaps[index]
            // A gap can contain a malformed key. Match the same row shape as the full scan.
            for (name in primary) {
                store.scanInBatches(name, startKey = gap.start, endKey = gap.endExclusive,
                    includeEnd = false, targetLimit = UInt.MAX_VALUE, batchSize = 32u) { row, _ ->
                    context.ensureActive()
                    val validLength = if (name == table) row.size > ownerEnd else row.size == ownerEnd + ULong.SIZE_BYTES
                    if (validLength && row.matchesRangePart(0, lengthPrefix)) {
                        val owner = Bytes(row.copyOfRange(lengthPrefix.size, ownerEnd))
                        throw StorageException("Primary table has missing or inconsistent creation metadata for $owner")
                    }
                    true
                }
            }
        }
        gaps.clear()
    }
}
