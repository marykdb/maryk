package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.toAdditionUpdate

/** Point requests cannot describe the old cache. Clear it, then send one snapshot per row. */
fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.appendPointOpening(
    rows: List<ValuesWithMetaData<DM>>,
    checkpoint: ULong,
) {
    add(InitialValuesUpdate(checkpoint, emptyList()))
    rows.forEachIndexed { index, row -> add(row.toAdditionUpdate(checkpoint, index)) }
}
