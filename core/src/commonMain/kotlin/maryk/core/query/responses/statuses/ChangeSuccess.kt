package maryk.core.query.responses.statuses

import maryk.core.models.IsRootDataModel
import maryk.core.models.SimpleQueryModel
import maryk.core.properties.definitions.InternalMultiTypeDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.number
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.numeric.UInt64
import maryk.core.query.changes.ChangeType
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.mapOfChangeDefinitions
import maryk.core.query.responses.statuses.StatusType.CHANGE_SUCCESS
import maryk.core.values.SimpleObjectValues

/** Change action was completed successfully with [version] */
data class ChangeSuccess<DM : IsRootDataModel>(
    val version: ULong,
    val changes: List<IsChange>?
) : IsChangeResponseStatus<DM> {
    override val statusType = CHANGE_SUCCESS

    /** Keys generated at this exact map path, in append order across all operations. */
    fun <K : Comparable<K>> addedKeys(reference: IncMapReference<K, *, *>): List<K> = buildList {
        for (change in changes.orEmpty()) {
            if (change !is IncMapAddition) continue
            for (addition in change.additions) {
                val source: IncMapReference<*, *, *> = addition.reference
                // Reference equality by display name alone cannot establish the key type.
                if (source !== reference && (source.propertyDefinition !== reference.propertyDefinition ||
                        !source.toStorageByteArray().contentEquals(reference.toStorageByteArray()))) continue
                @Suppress("UNCHECKED_CAST")
                addAll(checkNotNull(addition.addedKeys) { "Missing generated keys for $reference" } as List<K>)
            }
        }
    }

    /** Require exactly one key generated for this map. */
    fun <K : Comparable<K>> singleAddedKey(reference: IncMapReference<K, *, *>): K = addedKeys(reference).single()

    internal companion object : SimpleQueryModel<ChangeSuccess<*>>() {
        val version by number(1u, ChangeSuccess<*>::version, type = UInt64)
        val changes by list(
            index = 2u,
            getter = ChangeSuccess<*>::changes,
            required = false,
            valueDefinition = InternalMultiTypeDefinition(
                typeEnum = ChangeType,
                definitionMap = mapOfChangeDefinitions
            ),
            toSerializable = { TypedValue(it.changeType, it) },
            fromSerializable = { it.value }
        )

        override fun invoke(values: SimpleObjectValues<ChangeSuccess<*>>): ChangeSuccess<IsRootDataModel> =
            values.construct(ChangeSuccess<*>::version, ChangeSuccess<*>::changes, ::ChangeSuccess)
    }
}
