package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.toAdditionUpdate

/** Append a prefix-safe reconciliation after the caller has collected departure events. */
fun <DM : IsRootDataModel> MutableList<IsUpdateResponse<DM>>.appendOrderedOpeningSnapshots(
    cachedKeys: List<Key<DM>>,
    rows: List<ValuesWithMetaData<DM>>,
    checkpoint: ULong,
) {
    val cachedKeySet = cachedKeys.toHashSet()
    // A state restore can reuse the key and revisions of a previously cached lifetime.
    // Remove matching cache rows before inserting complete snapshots in final order.
    for (row in rows) {
        if (row.key in cachedKeySet) add(RemovalUpdate(row.key, checkpoint, NotInRange))
    }
    rows.forEachIndexed { index, row ->
        add(row.toAdditionUpdate(checkpoint, index))
    }
}
