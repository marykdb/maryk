package maryk.datastore.rocksdb.processors.helpers

import maryk.core.models.IsRootDataModel
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.graph.RootPropRefGraph
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.processors.LAST_VERSION_INDICATOR
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.shared.simpleScalarReadProperty
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.compareToRange

/** Skip unselected collection subtrees, retaining the ordinary decoder for selected cells. */
internal fun <DM : IsRootDataModel> DM.prepareProjectedQualifiers(select: RootPropRefGraph<DM>?): List<ByteArray>? {
    val properties = select?.properties ?: return null
    if (properties.isEmpty()) return recordMetadataQualifiers
    if (properties.size !in 1..16 || properties.any { simpleScalarReadProperty(it) == null }) return null
    // Small scalar records already have an efficient sequential path. Seek only
    // when an unselected complex property could contain many physical cells.
    if (none { property ->
        property.definition !is IsSimpleValueDefinition<*, *> && properties.none { it.index == property.index }
    }) return null
    val qualifiers = ArrayList<ByteArray>(properties.size + recordMetadataQualifiers.size)
    for (property in properties) {
        qualifiers += (property as IsDefinitionWrapper<*, *, *, *>).ref().toStorageByteArray()
    }
    qualifiers += recordMetadataQualifiers
    qualifiers.sortWith { a, b -> a.compareTo(b) }
    return qualifiers
}

private val recordMetadataQualifiers = listOf(byteArrayOf(SOFT_DELETE_INDICATOR), byteArrayOf(LAST_VERSION_INDICATOR))

/** Qualifiers contain no record keys and can be reused within one request. */
internal fun projectedQualifierRetriever(
    iterator: DBIterator,
    keyBytes: ByteArray,
    qualifiers: List<ByteArray>?,
    onQualifier: (ByteArray) -> Unit,
): ((((Int) -> Byte, Int) -> Unit) -> Boolean)? {
    return if (qualifiers == null) null else ProjectedQualifierReader(iterator, keyBytes, qualifiers, onQualifier)
}

private class ProjectedQualifierReader(
    private val iterator: DBIterator,
    private val keyBytes: ByteArray,
    private val qualifiers: List<ByteArray>,
    private val onQualifier: (ByteArray) -> Unit,
) : ((((Int) -> Byte, Int) -> Unit) -> Boolean) {
    private var gaps = 0
    private var targetIndex = 0
    private var seekKey: ByteArray? = null

    override fun invoke(resultHandler: ((Int) -> Byte, Int) -> Unit): Boolean {
        if (targetIndex >= qualifiers.size) return false
        // After two gaps try one direct seek. Resume sequential reads immediately
        // afterwards so an isolated collection doesn't penalize the rest of the row.
        val direct = gaps == 2
        val previousGaps = gaps
        gaps = 0
        var current: ByteArray? = null
        if (!direct) {
            iterator.next()
            if (!iterator.isValid()) return exhausted()
            current = iterator.key()
        }
        while (targetIndex < qualifiers.size) {
            val suffix = qualifiers[targetIndex++]
            // Compare the two parts directly. Only a seek needs a contiguous key.
            val order = if (current == null) 1 else {
                val prefix = keyBytes.compareToRange(current, 0, minOf(keyBytes.size, current.size))
                if (prefix != 0) prefix else suffix.compareToRange(current, keyBytes.size)
            }
            if (order > 0) {
                // seek consumes its argument synchronously. The callback only sees iterator keys.
                val size = keyBytes.size + suffix.size
                val target = seekKey?.takeIf { it.size == size } ?: keyBytes.copyOf(size).also { seekKey = it }
                suffix.copyInto(target, keyBytes.size)
                if (!direct) gaps = previousGaps + 1
                iterator.seek(target)
                current = if (iterator.isValid()) iterator.key() else return exhausted()
                if (!current.contentEquals(target)) continue
            }
            if (order >= 0 && current != null) {
                // A direct seek must never revisit a duplicate selection.
                if (gaps == 2) {
                    while (targetIndex < qualifiers.size && qualifiers[targetIndex].contentEquals(suffix)) targetIndex++
                }
                val qualifier = current
                onQualifier(qualifier)
                resultHandler({ qualifier[keyBytes.size + it] }, qualifier.size - keyBytes.size)
                return true
            }
        }
        return false
    }

    private fun exhausted(): Boolean {
        targetIndex = qualifiers.size
        return false
    }
}
