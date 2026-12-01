package maryk.datastore.memory.records.index

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
/** Defines a single [owner] at [version] for [value]. */
internal class IndexValue<DM : IsRootDataModel, T : Any>(
    override val value: T,
    override val owner: IndexOwner<DM>,
    override val version: HLC
) : IsIndexItem<DM, T>
