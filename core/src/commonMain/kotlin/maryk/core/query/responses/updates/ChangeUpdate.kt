package maryk.core.query.responses.updates

import maryk.core.models.IsRootDataModel
import maryk.core.models.SimpleQueryModel
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.SInt32
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.changes.ChangeType
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.mapOfChangeDefinitions
import maryk.core.query.responses.statuses.addKey
import maryk.core.query.responses.updates.UpdateResponseType.Change
import maryk.core.values.SimpleObjectValues
import maryk.core.values.construct

/** Update response describing a change to query results with [changes] at [key] */
data class ChangeUpdate<DM: IsRootDataModel>(
    val key: Key<DM>,
    override val version: ULong,
    // The index within the current order
    val index: Int,
    val changes: List<IsChange>
) : IsUpdateResponse<DM> {
    override val type = Change

    internal companion object : SimpleQueryModel<ChangeUpdate<*>>() {
        val key by addKey(ChangeUpdate<*>::key)
        val version by number(2u, getter = ChangeUpdate<*>::version, type = UInt64)
        val index by number(3u, getter = ChangeUpdate<*>::index, type = SInt32)
        val changes by list(
            index = 4u,
            getter = ChangeUpdate<*>::changes,
            default = emptyList(),
            valueDefinition = InternalMultiTypeDefinition(
                typeEnum = ChangeType,
                definitionMap = mapOfChangeDefinitions
            ),
            toSerializable = { TypedValue(it.changeType, it) },
            fromSerializable = { it.value }
        )

        override fun invoke(values: SimpleObjectValues<ChangeUpdate<*>>): ChangeUpdate<IsRootDataModel> =
            values.construct(
                ChangeUpdate<IsRootDataModel>::key,
                ChangeUpdate<IsRootDataModel>::version,
                ChangeUpdate<IsRootDataModel>::index,
                ChangeUpdate<IsRootDataModel>::changes,
                ::ChangeUpdate
            )
    }
}
