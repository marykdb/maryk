package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.lib.extensions.compare.compareTo
import maryk.core.exceptions.TypeException
import maryk.core.models.IsRootDataModel
import maryk.core.models.emptyValues
import maryk.core.processors.datastore.readStorageToValues
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.wrapper.FixedBytesDefinitionWrapper
import maryk.core.properties.definitions.wrapper.FlexBytesDefinitionWrapper
import maryk.core.properties.enum.TypeEnum
import maryk.core.properties.references.decodeStorageIndex
import maryk.core.properties.types.TypedValue
import maryk.core.values.ValueItem
import maryk.core.values.MutableValueItems
import maryk.core.query.ValuesWithMetaData
import maryk.datastore.memory.records.DataRecord
import maryk.datastore.memory.records.DataRecordHistoricValues
import maryk.datastore.memory.records.DataRecordNode
import maryk.datastore.memory.records.DataRecordValue
import maryk.datastore.memory.records.DeletedValue
import maryk.datastore.memory.records.IsDataRecordValue
import maryk.datastore.memory.records.lastVersionIndex

/**
 * Processes [record] values to a ValuesWithMeta object
 */
internal fun <DM : IsRootDataModel> DM.recordToValueWithMeta(
    select: RootPropRefGraph<DM>?,
    toVersion: HLC?,
    record: DataRecord<DM>,
    projectedQualifiers: List<ByteArray>? = null,
    simpleRoots: SimpleRootRead? = null,
): ValuesWithMetaData<DM>? {
    if (toVersion != null && record.firstVersion > toVersion) return null
    if (toVersion == null && select == null && record.values.size >= 32 && size <= 16) {
        readCurrentRootStringCollections(record)?.let { return it }
    }
    if (toVersion == null && record.values.size <= 15 && (select == null || select.properties.isNotEmpty())) {
        readSimpleRootValues(select, record, simpleRoots)?.let { return it }
    }
    if (toVersion == null && projectedQualifiers != null) {
        readProjectedRootValues(record, projectedQualifiers)?.let { return it }
    }
    var valueIndex = -1
    var maxVersion = if (toVersion == null) record.lastVersion else record.historicalVersionAt(toVersion)

    val values = if (select != null && select.properties.isEmpty()) {
        // Don't read the values if no values are selected
        this.emptyValues()
    } else {
        this.readStorageToValues(
            getQualifier = if (projectedQualifiers == null) {
                { resultHandler ->
                    val qualifier = record.values.getOrNull(++valueIndex)?.reference
                    qualifier?.let { q ->
                        resultHandler({ q[it] }, q.size); true
                    } == true
                }
            } else {
                var targetIndex = 0
                nextProjected@{ resultHandler ->
                    while (targetIndex < projectedQualifiers.size) {
                        val target = projectedQualifiers[targetIndex++]
                        val found = record.values.binarySearch(fromIndex = valueIndex + 1) { it.reference compareTo target }
                        if (found < 0) {
                            valueIndex = -found - 2
                        } else {
                            valueIndex = found
                            val qualifier = record.values[found].reference
                            resultHandler({ qualifier[it] }, qualifier.size)
                            return@nextProjected true
                        }
                    }
                    false
                }
            },
            select = select,
            processValue = { _, _ ->
                val latest = record.values[valueIndex].visibleValue(toVersion)
                if (toVersion == null && latest != null && latest.version > maxVersion) {
                    maxVersion = latest.version
                }
                when (latest) {
                    is DataRecordValue<*> -> latest.value
                    is DeletedValue<*>, null -> null
                    else -> throw TypeException("Unknown value type")
                }
            }
        )
    }

    // Record identity survives even when its last optional property has been removed.
    return ValuesWithMetaData(
        key = record.key,
        values = values,
        isDeleted = record.isDeleted(toVersion),
        firstVersion = record.firstVersion.timestamp,
        lastVersion = maxVersion.timestamp
    )
}

/** Historical revisions include unselected cells and replay revisions with no changed cells. */
internal fun DataRecord<*>.historicalVersionAt(cutoff: HLC): HLC {
    if (cutoff == firstVersion) return firstVersion
    var latest = firstVersion
    for (node in values) {
        val version = node.visibleValue(cutoff)?.version ?: continue
        if (version > latest) latest = version
    }
    val replay = replayWatermarks.lastOrNull { it <= cutoff.timestamp }
    return if (replay != null && replay > latest.timestamp) HLC(replay) else latest
}

internal fun DataRecordNode.visibleValue(cutoff: HLC?): IsDataRecordValue<*>? = when (this) {
    is DataRecordValue<*> -> takeIf { cutoff == null || version <= cutoff }
    is DeletedValue<*> -> takeIf { cutoff == null || version <= cutoff }
    is DataRecordHistoricValues<*> -> if (cutoff == null) toAdd ?: history.lastOrNull()
        else history.getOrNull(history.lastVersionIndex(cutoff) { it.version })
}

/** Only schema facts are shared across a scan. Qualifiers and values are checked on every row. */
internal class SimpleRootRead {
    var verified = 0
}

/** The general reader owns nested, typed, deleted-object and custom-reference shapes. */
private fun <DM : IsRootDataModel> DM.readSimpleRootValues(
    select: RootPropRefGraph<DM>?,
    record: DataRecord<DM>,
    simpleRoots: SimpleRootRead?,
): ValuesWithMetaData<DM>? {
    var maxVersion = record.lastVersion
    // The validated scalar qualifiers below have root indices 1 through 15.
    var selectedRoots = 0
    if (select != null) for (property in select.properties) {
        if (property.index in 1u..15u) selectedRoots = selectedRoots or (1 shl property.index.toInt())
    }
    val values = emptyValues()
    var previousIndex = 0
    for (node in record.values) {
        val qualifier = node.reference
        if (qualifier.size != 1) return null
        val byte = qualifier[0].toInt()
        if (byte < 0 || byte and 7 != 1) return null
        val index = byte ushr 3
        if (index <= previousIndex) return null
        previousIndex = index
        val bit = 1 shl index
        if (simpleRoots == null || simpleRoots.verified and bit == 0) {
            val wrapper = this[index.toUInt()] ?: return null
            if (wrapper !is FlexBytesDefinitionWrapper<*, *, *, *, *> &&
                wrapper !is FixedBytesDefinitionWrapper<*, *, *, *, *>) return null
            if (wrapper.definition !is IsSimpleValueDefinition<*, *>) return null
            if (simpleRoots != null) simpleRoots.verified = simpleRoots.verified or bit
        }
        val latest = node.visibleValue(null)
        if (latest is DataRecordValue<*> && (latest.value is TypeEnum<*> || latest.value is TypedValue<*, *>)) return null
        if (select != null && selectedRoots and bit == 0) continue
        when (latest) {
            is DataRecordValue<*> -> {
                if (latest.version > maxVersion) maxVersion = latest.version
                values.mutate { arrayOf(ValueItem(index.toUInt(), latest.value)) }
            }
            is DeletedValue<*> -> if (latest.version > maxVersion) maxVersion = latest.version
            null -> Unit
            else -> throw TypeException("Unknown value type")
        }
    }
    return ValuesWithMetaData(
        key = record.key,
        values = values,
        isDeleted = false, // A soft-delete marker would have selected the general reader.
        firstVersion = record.firstVersion.timestamp,
        lastVersion = maxVersion.timestamp,
    )
}

/** Project only canonical root-scalar qualifiers proved by the request planner. */
private fun <DM : IsRootDataModel> DM.readProjectedRootValues(
    record: DataRecord<DM>,
    targets: List<ByteArray>,
): ValuesWithMetaData<DM>? {
    var latestVersion = record.lastVersion
    var nextIndex = 0
    val items = ArrayList<ValueItem>(targets.size)
    for (target in targets) {
        val index = record.values.binarySearch(fromIndex = nextIndex) { it.reference compareTo target }
        if (index < 0) {
            nextIndex = -index - 1
            continue
        }
        nextIndex = index + 1
        val newest = record.values[index].visibleValue(null) ?: continue
        if (newest.version > latestVersion) latestVersion = newest.version
        if (target.contentEquals(objectSoftDeleteQualifier) || newest !is DataRecordValue<*>) continue
        val value = newest.value
        if (value is TypeEnum<*> || value is TypedValue<*, *>) return null
        if (value is Unit) continue
        var offset = 0
        val propertyIndex = decodeStorageIndex({ target[offset++] }) { index, _ -> index }
        items += ValueItem(propertyIndex, value)
    }
    return ValuesWithMetaData(
        key = record.key,
        values = emptyValues().copy(MutableValueItems(items)),
        isDeleted = record.isDeleted(null),
        firstVersion = record.firstVersion.timestamp,
        lastVersion = latestVersion.timestamp,
    )
}
