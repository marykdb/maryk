package maryk.datastore.memory.records.index

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
/** References a record lifetime at a particular [version]. */
internal interface IsRecordAtVersion<DM : IsRootDataModel> {
    val owner: IndexOwner<DM>?
    val version: HLC
    val releasedOwner: IndexOwner<DM>? get() = null
    fun ownerAtVersion(version: HLC) = owner.takeIf { version >= this.version }
}
