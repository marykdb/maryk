package maryk.datastore.memory.records.index

import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key

/** One lifetime of a key. Copies of an existing record share this owner. */
internal class IndexOwner<DM : IsRootDataModel>(val key: Key<DM>)

/** A release names the owner it removes, even when prepared history is reordered. */
internal class OwnedIndexRelease<DM : IsRootDataModel>(
    override val owner: IndexOwner<DM>?,
    override val version: HLC,
    override val releasedOwner: IndexOwner<DM>,
) : IsRecordAtVersion<DM>
