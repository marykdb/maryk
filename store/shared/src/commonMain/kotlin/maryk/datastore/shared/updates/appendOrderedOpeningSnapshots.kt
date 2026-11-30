package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.updates.IsUpdateResponse

/** Append a prefix-safe reconciliation after the caller has collected departure events. */
fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.appendOrderedOpeningSnapshots(
    cachedKeys: List<Key<DM>>,
    rows: List<ValuesWithMetaData<DM>>,
    checkpoint: ULong,
) {
    addAll(orderedScanOpeningEvents(cachedKeys, rows, QueryCheckpoint(checkpoint), this))
}
