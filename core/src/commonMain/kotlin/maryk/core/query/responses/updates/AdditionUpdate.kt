package maryk.core.query.responses.updates

import maryk.core.exceptions.ContextNotFoundException
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.SimpleQueryModel
import maryk.core.models.TypedValuesDataModel
import maryk.core.properties.definitions.boolean
import maryk.core.properties.definitions.contextual.embedContextual
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Key
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.RequestContext
import maryk.core.query.responses.statuses.addKey
import maryk.core.query.responses.updates.UpdateResponseType.Addition
import maryk.core.values.SimpleObjectValues
import maryk.core.values.Values
import maryk.core.values.construct

/** Update response describing an addition to query result of [values] at [key] */
data class AdditionUpdate<DM: IsRootDataModel>(
    val key: Key<DM>,
    override val version: ULong,
    val firstVersion: ULong,
    val insertionIndex: Int,
    val isDeleted: Boolean,
    val values: Values<DM>,
    /** Source row revision when this snapshot is delivered at a later query checkpoint. */
    val recordVersion: ULong?
) : IsUpdateResponse<DM> {
    init {
        require(recordVersion == null || recordVersion in firstVersion..version) {
            "Snapshot record revision must be between its creation and the response checkpoint"
        }
    }

    constructor(key: Key<DM>, version: ULong, firstVersion: ULong, insertionIndex: Int, isDeleted: Boolean, values: Values<DM>) :
        this(key, version, firstVersion, insertionIndex, isDeleted, values, null)

    // Keep the original copy and default-argument signatures for existing clients.
    fun copy(
        key: Key<DM> = this.key, version: ULong = this.version, firstVersion: ULong = this.firstVersion,
        insertionIndex: Int = this.insertionIndex, isDeleted: Boolean = this.isDeleted, values: Values<DM> = this.values,
    ) = AdditionUpdate(key, version, firstVersion, insertionIndex, isDeleted, values, recordVersion)

    override val type = Addition

    companion object : SimpleQueryModel<AdditionUpdate<*>>() {
        val key by addKey(AdditionUpdate<*>::key)
        val version by number(2u, getter = AdditionUpdate<*>::version, type = UInt64)
        val firstVersion by number(3u, getter = AdditionUpdate<*>::firstVersion, type = UInt64)
        val insertionIndex by number(4u, getter = AdditionUpdate<*>::insertionIndex, type = SInt32)
        val isDeleted by boolean(index = 5u, getter = AdditionUpdate<*>::isDeleted)
        val values by embedContextual(
            index = 6u,
            getter = AdditionUpdate<*>::values,
            contextualResolver = { context: RequestContext? ->
                @Suppress("UNCHECKED_CAST")
                context?.dataModel as? TypedValuesDataModel<IsValuesDataModel>
                    ?: throw ContextNotFoundException()
            }
        )

        val recordVersion by number(7u, AdditionUpdate<*>::recordVersion, UInt64, required = false)

        override fun invoke(values: SimpleObjectValues<AdditionUpdate<*>>): AdditionUpdate<IsRootDataModel> =
            values.construct(
                AdditionUpdate<IsRootDataModel>::key,
                AdditionUpdate<IsRootDataModel>::version,
                AdditionUpdate<IsRootDataModel>::firstVersion,
                AdditionUpdate<IsRootDataModel>::insertionIndex,
                AdditionUpdate<IsRootDataModel>::isDeleted,
                AdditionUpdate<IsRootDataModel>::values,
                AdditionUpdate<IsRootDataModel>::recordVersion,
                ::AdditionUpdate
            )
    }
}

/** A complete row entering a catch-up result at the query checkpoint. */
fun <DM : IsRootDataModel> ValuesWithMetaData<DM>.toAdditionUpdate(checkpoint: ULong, insertionIndex: Int) =
    AdditionUpdate(key, checkpoint, firstVersion, insertionIndex, isDeleted, values, lastVersion.takeIf { it != checkpoint })
