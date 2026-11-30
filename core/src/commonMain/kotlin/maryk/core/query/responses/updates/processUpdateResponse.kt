package maryk.core.query.responses.updates

import maryk.core.models.IsRootDataModel
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange

/**
 * Materialize a complete getUpdates or scanUpdates response against the client's previous view.
 * Events arrive in version order, but their indices describe the finished query result.
 * A client resuming from a version must supply the corresponding previous rows.
 */
fun <DM : IsRootDataModel> processUpdateResponse(
    response: UpdatesResponse<DM>,
    previousResults: List<ValuesWithMetaData<DM>>,
): List<ValuesWithMetaData<DM>> {
    val order = response.updates.firstOrNull() as? OrderedKeysUpdate<DM>
        ?: throw IllegalArgumentException("Expected an ordered GetUpdates or ScanUpdates response")
    response.orderedView?.let { view ->
        require(view.version == order.version && order.keys.size <= view.values.size &&
            order.keys.indices.all { order.keys[it] == view.values[it].key }
        ) {
            "Ordered update snapshot disagrees with the query checkpoint or keys"
        }
        val missingSlots = view.values.size - order.keys.size
        if (missingSlots > 0) {
            val orderedKeys = order.keys.toHashSet()
            val deletionKeys = response.updates.mapNotNullTo(HashSet()) { update ->
                (update as? RemovalUpdate<DM>)?.takeIf { it.reason == HardDelete && it.key !in orderedKeys }?.key
            }
            val extraRows = view.values.drop(order.keys.size)
            val extraKeys = extraRows.mapTo(HashSet()) { it.key }
            require(missingSlots <= deletionKeys.size && extraKeys.size == missingSlots && extraKeys.none { it in orderedKeys }) {
                "Ordered update snapshot has invalid refill rows"
            }
            val deletionVersions = response.updates.filterIsInstance<RemovalUpdate<DM>>()
                .filter { it.reason == HardDelete && it.key in extraKeys }
                .groupingBy { it.key }.fold(0uL) { version, removal -> maxOf(version, removal.version) }
            require(extraRows.none { row -> deletionVersions[row.key]?.let { it >= row.firstVersion } == true }) {
                "Ordered update snapshot includes a deleted lifetime"
            }
        }
        return view.values
    }
    val initialRows = previousResults.associateBy { it.key }
    val rows = initialRows.toMutableMap()
    for (index in 1 until response.updates.size) {
        when (val event = response.updates[index]) {
            is AdditionUpdate -> {
                val current = rows[event.key]
                if (current?.isFromLaterLifetime(event.firstVersion) != true) {
                    val incoming = event.toRow()
                    if (current == null || current.firstVersion != incoming.firstVersion ||
                        current.lastVersion <= incoming.lastVersion
                    ) {
                        rows[event.key] = incoming
                    }
                }
            }
            is ChangeUpdate -> {
                // A later complete addition can supply a key that has no cached base yet.
                val row = rows[event.key]
                if (row != null && !row.isFromLaterLifetime(event.version)) {
                    // Use the caller's baseline so distinct edits at a newer shared revision still apply.
                    val initial = initialRows[event.key]
                    if (initial == null || initial.firstVersion != row.firstVersion || event.version > initial.lastVersion) {
                        rows[event.key] = row.withChange(event)
                    }
                }
            }
            is RemovalUpdate -> rows[event.key]?.let { if (event.removes(it)) rows.remove(event.key) }
            else -> throw IllegalArgumentException("Unexpected event in ordered updates: ${event.type}")
        }
    }
    return order.keys.map(rows::getValue)
}

/** Apply an individual live value update. For an ordered catch-up response, pass the whole response. */
fun <DM: IsRootDataModel> processUpdateResponse(response: IsUpdateResponse<DM>, previousResults: List<ValuesWithMetaData<DM>>) =
    when (response) {
        is InitialValuesUpdate<DM> -> response.values
        is InitialChangesUpdate<DM> -> throw IllegalArgumentException("processUpdateResponse cannot work with Change requests/responses")
        is AdditionUpdate<DM> -> {
            if (previousResults.any { it.key == response.key && it.isFromLaterLifetime(response.firstVersion) }) {
                previousResults
            } else buildList(previousResults.size + 1) {
                addAll(previousResults)
                add(response.insertionIndex, response.toRow())
            }
        }
        is ChangeUpdate<DM> -> {
            val oldIndex = if (response.key == previousResults.getOrNull(response.index)?.key) {
                response.index
            } else {
                previousResults.indexOfFirst { it.key == response.key }
            }
            val value = previousResults.getOrNull(oldIndex)
                ?: throw IllegalStateException("Could not find changed value in previous results: $response")
            when {
                value.isFromLaterLifetime(response.version) -> previousResults
                oldIndex == response.index -> previousResults.mapIndexed { index, row ->
                    if (index == oldIndex) row.withChange(response) else row
                }
                else -> buildList(previousResults.size) {
                    addAll(previousResults)
                    removeAt(oldIndex)
                    add(response.index, value.withChange(response))
                }
            }
        }
        is RemovalUpdate<DM> -> previousResults.filterNot(response::removes)
        is OrderedKeysUpdate<DM> -> previousResults
        else -> throw IllegalStateException("Unknown update response type: $response")
    }

internal fun <DM : IsRootDataModel> AdditionUpdate<DM>.toRow() =
    ValuesWithMetaData(key = key, firstVersion = firstVersion, lastVersion = recordVersion ?: version, values = values, isDeleted = isDeleted)

private fun ValuesWithMetaData<*>.isFromLaterLifetime(revision: ULong) = firstVersion > revision

// Membership removals carry the query checkpoint. Record deletions carry a record revision.
private fun <DM : IsRootDataModel> RemovalUpdate<DM>.removes(row: ValuesWithMetaData<DM>) =
    row.key == key && (reason == NotInRange || !row.isFromLaterLifetime(version))

private fun <DM: IsRootDataModel> ValuesWithMetaData<DM>.withChange(response: ChangeUpdate<DM>) =
    ValuesWithMetaData(
        key = response.key,
        firstVersion = firstVersion,
        lastVersion = response.version,
        values = values.change(response.changes),
        isDeleted = response.changes.filterIsInstance<ObjectSoftDeleteChange>().lastOrNull()?.isDeleted ?: isDeleted
    )
