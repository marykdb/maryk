package maryk.datastore.memory.processors

import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.IsChangesRequest
import maryk.datastore.memory.records.DataRecord

internal data class RecordVersionedChanges<DM : IsRootDataModel>(
    val record: DataRecord<DM>,
    val versionedChange: VersionedChanges
)

private val historyVersionOrder = Comparator<RecordVersionedChanges<*>> { first, second ->
    first.versionedChange.version.compareTo(second.versionedChange.version)
}

/** Only updates need the originating record for each revision of a single lifetime. */
internal fun <DM : IsRootDataModel> IsChangesRequest<DM, *>.recordHistoryChanges(
    historyRecords: List<DataRecord<DM>>,
    keepAllVersions: Boolean,
    projectedQualifiers: List<ByteArray>? = null,
): List<VersionedChanges> {
    if (historyRecords.size == 1) {
        return dataModel.singleRecordVersionedChanges(
            select, fromVersion, toVersion, maxVersions, historyRecords.single(), keepAllVersions, projectedQualifiers,
        )
    }
    return dataModel.recordHistoryToVersionedChanges(
        select, fromVersion, toVersion, maxVersions, null, historyRecords, keepAllVersions, projectedQualifiers,
    ).map { it.versionedChange }
}

internal fun <DM : IsRootDataModel> DM.recordHistoryToVersionedChanges(
    select: RootPropRefGraph<DM>?,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    sortingKey: ByteArray?,
    historyRecords: List<DataRecord<DM>>,
    keepAllVersions: Boolean,
    projectedQualifiers: List<ByteArray>? = null,
): List<RecordVersionedChanges<DM>> {
    if (historyRecords.size == 1) {
        val record = historyRecords.single()
        return singleRecordVersionedChanges(
            select, fromVersion, toVersion, maxVersions, record, keepAllVersions, projectedQualifiers,
        ).map { RecordVersionedChanges(record, it) }
    }
    val allChanges = ArrayList<RecordVersionedChanges<DM>>()
    for (historyRecord in historyRecords) {
        val changes = recordToObjectChanges(
            select = select,
            fromVersion = fromVersion,
            toVersion = toVersion,
            maxVersions = maxVersions,
            retainCreationAndLookahead = true,
            sortingKey = sortingKey,
            record = historyRecord,
            keepAllVersions = keepAllVersions,
            projectedQualifiers = projectedQualifiers,
        )?.changes.orEmpty()
        changes.mapTo(allChanges) { RecordVersionedChanges(historyRecord, it) }
    }

    if (allChanges.isEmpty()) {
        return emptyList()
    }
    if (!allChanges.isSortedWith(historyVersionOrder)) {
        allChanges.sortWith(historyVersionOrder)
    }

    val creationChanges = allChanges.filter { ObjectCreate in it.versionedChange.changes }
    val nonCreationChanges = allChanges.filterNot { ObjectCreate in it.versionedChange.changes }
    if (keepAllVersions && maxVersions > 1u && nonCreationChanges.size.toUInt() <= maxVersions) return allChanges
    val keptNonCreationChanges = nonCreationChanges.takeLast(minOf(nonCreationChanges.size.toUInt(), maxVersions).toInt())
    val laterChangedReferencesByRecord = keptNonCreationChanges
        .groupBy { it.record }
        .mapValues { (_, changes) ->
            changes.flatMapTo(mutableSetOf()) { recordChange ->
                recordChange.versionedChange.changes.flatMap { change ->
                    when (change) {
                        is Change -> change.referenceValuePairs.map { it.reference }
                        else -> emptyList()
                    }
                }
            }
        }

    val normalizedCreationChanges = creationChanges.map { creationChange ->
        val laterChangedReferences = laterChangedReferencesByRecord[creationChange.record].orEmpty()
        if (laterChangedReferences.isEmpty()) {
            creationChange
        } else {
            val filteredChanges = creationChange.versionedChange.changes.mapNotNull { change ->
                when (change) {
                    is Change -> change.referenceValuePairs
                        .filterNot { it.reference in laterChangedReferences }
                        .takeIf { it.isNotEmpty() }
                        ?.let { Change(*it.toTypedArray()) }
                    else -> change
                }
            }

            RecordVersionedChanges(
                record = creationChange.record,
                versionedChange = VersionedChanges(
                    version = creationChange.versionedChange.version,
                    changes = filteredChanges
                )
            )
        }
    }
    return (normalizedCreationChanges + keptNonCreationChanges).sortedWith(historyVersionOrder)
}

/** The cell reader already orders one incarnation; only its retained deltas need normalization. */
private fun <DM : IsRootDataModel> DM.singleRecordVersionedChanges(
    select: RootPropRefGraph<DM>?,
    fromVersion: ULong,
    toVersion: ULong?,
    maxVersions: UInt,
    record: DataRecord<DM>,
    keepAllVersions: Boolean,
    projectedQualifiers: List<ByteArray>?,
): List<VersionedChanges> {
    val changes = recordToObjectChanges(
        select = select,
        fromVersion = fromVersion,
        toVersion = toVersion,
        maxVersions = maxVersions,
        retainCreationAndLookahead = true,
        sortingKey = null,
        record = record,
        keepAllVersions = keepAllVersions,
        projectedQualifiers = projectedQualifiers,
    )?.changes ?: return emptyList()
    // The cell reader emits at most one creation per lifetime. Replay watermarks
    // can precede it, so do not assume it occupies the first position.
    val creationIndex = changes.indexOfFirst { ObjectCreate in it.changes }
    if (creationIndex < 0) {
        return if (changes.size.toUInt() <= maxVersions) changes else changes.takeLast(maxVersions.toInt())
    }
    val deltaCount = changes.size - 1
    if (deltaCount == 0 || (keepAllVersions && maxVersions > 1u && deltaCount.toUInt() <= maxVersions)) return changes
    val retained = minOf(deltaCount.toUInt(), maxVersions).toInt()
    val dropped = deltaCount - retained
    val firstKept = if (creationIndex < dropped) dropped + 1 else dropped
    // Repeated edits to one field need neither a set nor repeated reference hashing.
    var firstReference: AnyPropertyReference? = null
    var otherReferences: MutableSet<AnyPropertyReference>? = null
    for (index in firstKept until changes.size) {
        if (index == creationIndex) continue
        for (change in changes[index].changes) if (change is Change) {
            for (pair in change.referenceValuePairs) {
                val reference = pair.reference
                if (firstReference == null) firstReference = reference
                else if (reference !== firstReference) {
                    if (otherReferences == null) otherReferences = mutableSetOf()
                    otherReferences.add(reference)
                }
            }
        }
    }
    val creation = changes[creationIndex]
    val normalized = if (firstReference == null) creation else creation.copy(
        changes = creation.changes.mapNotNull { change ->
            when (change) {
                is Change -> change.referenceValuePairs
                    .filterNot { it.reference == firstReference || otherReferences?.contains(it.reference) == true }
                    .takeIf { it.isNotEmpty() }
                    ?.let { Change(*it.toTypedArray()) }
                else -> change
            }
        },
    )
    val result = ArrayList<VersionedChanges>(retained + 1)
    if (creationIndex < firstKept) result += normalized
    for (index in firstKept until changes.size) {
        result += if (index == creationIndex) normalized else changes[index]
    }
    return result
}
