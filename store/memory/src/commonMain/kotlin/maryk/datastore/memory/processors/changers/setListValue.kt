package maryk.datastore.memory.processors.changers

import maryk.core.clock.HLC
import maryk.core.processors.datastore.ValueWriter
import maryk.core.processors.datastore.writeListToStorage
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.TypedPropertyReference
import maryk.core.properties.types.Bytes
import maryk.datastore.memory.records.DataRecordNode
import maryk.datastore.memory.processors.canonicalStoredValue
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart

/** Replace the complete list subtree so shifted complex items keep their descendants. */
internal fun <T : Any> setListValue(
    values: MutableList<DataRecordNode>,
    reference: TypedPropertyReference<out List<T>>,
    newList: List<T>,
    originalCount: Int,
    version: HLC,
    keepAllVersions: Boolean
): Boolean {
    val prefix = reference.toStorageByteArray()
    val expected = mutableListOf<Pair<ByteArray, Any>>()
    val writer: ValueWriter<IsPropertyDefinition<*>> = { _, qualifier, definition, value ->
        expected += qualifier to canonicalStoredValue(definition, value)
    }
    writeListToStorage(prefix.size, reference::writeStorageBytes, writer,
        reference.comparablePropertyDefinition, newList)

    var changed = originalCount != newList.size
    // Storage qualifiers are ordered. Only this contiguous prefix can be removed.
    val start = values.binarySearch { it.reference compareTo prefix }.let { if (it < 0) it.inv() else it }
    // Equal list sizes alone are insufficient for embedded items. Check every
    // stored qualifier, including the first one beyond the proposed subtree.
    if (expected.size <= values.size - start &&
        values.getOrNull(start + expected.size)?.reference?.matchesRangePart(0, prefix) != true &&
        expected.indices.all { values[start + it].reference.contentEquals(expected[it].first) }
    ) {
        for (i in expected.indices) {
            val (qualifier, value) = expected[i]
            if (setValueAtIndex(values, start + i, qualifier, value, version, keepAllVersions) != null) changed = true
        }
        return changed
    }

    val expectedReferences = expected.mapTo(hashSetOf()) { Bytes(it.first) }
    val currentReferences = mutableListOf<ByteArray>()
    for (i in start until values.size) {
        val qualifier = values[i].reference
        if (!qualifier.matchesRangePart(0, prefix)) break
        currentReferences.add(qualifier)
    }
    for (qualifier in currentReferences) {
        if (Bytes(qualifier) !in expectedReferences) {
            val index = values.binarySearch { it.reference compareTo qualifier }
            if (deleteByIndex<Any>(values, index, qualifier, version, keepAllVersions) != null) changed = true
        }
    }
    for ((qualifier, value) in expected) {
        val index = values.binarySearch { it.reference compareTo qualifier }
        if (setValueAtIndex(values, index, qualifier, value, version, keepAllVersions) != null) changed = true
    }
    return changed
}
