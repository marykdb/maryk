package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.updates.IsUpdateResponse

/** Expand snapshots read once per key into the caller's requested positions. */
fun <DM : IsRootDataModel> List<ValuesWithMetaData<DM>>.inPointRequestOrder(keys: List<Key<DM>>): List<ValuesWithMetaData<DM>> {
    val rowsByKey = associateBy { it.key }
    return keys.mapNotNull(rowsByKey::get)
}

/** Point requests cannot describe the old cache. Clear it, then send one snapshot per row. */
fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.appendPointOpening(
    rows: List<ValuesWithMetaData<DM>>,
    checkpoint: ULong,
) {
    addAll(pointOpeningEvents(rows, QueryCheckpoint(checkpoint)))
}
