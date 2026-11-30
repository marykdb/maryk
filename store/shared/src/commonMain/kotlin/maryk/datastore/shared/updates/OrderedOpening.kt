package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.toAdditionUpdate
import maryk.datastore.shared.sortChronologicalUpdates
import maryk.datastore.shared.stampMembershipRemovals

/** Reconcile a declared scan cache after the backend reads the snapshot and retained departures. */
internal fun <DM : IsRootDataModel> orderedScanOpeningEvents(
    cachedKeys: List<Key<DM>>,
    rows: List<ValuesWithMetaData<DM>>,
    checkpoint: QueryCheckpoint,
    departures: List<IsUpdateResponse<DM>>,
): List<IsUpdateResponse<DM>> = buildList {
    if (cachedKeys.isNotEmpty()) {
        val pendingResets = cachedKeys.toMutableSet()
        for (event in departures) {
            if (event is RemovalUpdate<DM> && event.reason == NotInRange) pendingResets.remove(event.key)
        }
        // A recorded deletion may predate the cached lifetime. Clear the declared
        // occurrences before inserting complete snapshots in final order.
        for (row in rows) {
            if (pendingResets.remove(row.key)) add(RemovalUpdate(row.key, checkpoint.value, NotInRange))
        }
        for (key in pendingResets) add(RemovalUpdate(key, checkpoint.value, NotInRange))
    }
    appendOpeningRows(rows, checkpoint)
}

/** Point requests cannot describe the old cache, so their opening starts with a full reset. */
internal fun <DM : IsRootDataModel> pointOpeningEvents(
    rows: List<ValuesWithMetaData<DM>>,
    checkpoint: QueryCheckpoint,
): List<IsUpdateResponse<DM>> = buildList(rows.size + 1) {
    add(InitialValuesUpdate(checkpoint.value, emptyList()))
    appendOpeningRows(rows, checkpoint)
}

private fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.appendOpeningRows(
    rows: List<ValuesWithMetaData<DM>>,
    checkpoint: QueryCheckpoint,
) {
    rows.forEachIndexed { index, row -> add(row.toAdditionUpdate(checkpoint.value, index)) }
}

/** Build either a finite point catch-up response or a position-safe live opening. */
fun <DM : IsRootDataModel> GetUpdatesRequest<DM>.buildPointUpdates(
    rows: List<ValuesWithMetaData<DM>>,
    chronological: List<IsUpdateResponse<DM>>,
    observedRevision: ULong,
    liveOpening: Boolean,
): UpdatesResponse<DM> {
    val checkpoint = QueryCheckpoint.forResponse(RecordRevision(observedRevision), fromVersion, toVersion)
    val orderedRows = rows.inPointRequestOrder(keys)
    val updates = buildList {
        addAll(chronological)
        sortChronologicalUpdates()
        add(0, OrderedKeysUpdate(orderedRows.map { it.key }, checkpoint.value))
        if (liveOpening) addAll(pointOpeningEvents(orderedRows, checkpoint))
    }
    return UpdatesResponse(
        dataModel, updates, FetchByKey,
        orderedView = if (liveOpening) null else InitialValuesUpdate(checkpoint.value, orderedRows),
    )
}

/** Turn retained deletion evidence or a query departure into an ordered removal. */
fun <DM : IsRootDataModel> Key<DM>.orderedDeparture(
    checkpoint: QueryCheckpoint,
    hardDeleteRevision: ULong?,
    softDeleteRevision: ULong?,
): RemovalUpdate<DM> = when {
    hardDeleteRevision != null -> RemovalUpdate(this, hardDeleteRevision, HardDelete)
    softDeleteRevision != null -> RemovalUpdate(this, softDeleteRevision, SoftDelete)
    else -> RemovalUpdate(this, checkpoint.value, NotInRange)
}

/** Finalize the scan envelope after the adapter has assembled its events and ordered rows. */
fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.finishOrderedScanUpdates(
    keys: List<Key<DM>>,
    checkpoint: QueryCheckpoint,
    sortingKeys: List<Bytes>?,
    stampMembership: Boolean = false,
) {
    if (stampMembership) stampMembershipRemovals(checkpoint.value)
    sortChronologicalUpdates()
    add(0, OrderedKeysUpdate(keys, checkpoint.value, sortingKeys))
}
