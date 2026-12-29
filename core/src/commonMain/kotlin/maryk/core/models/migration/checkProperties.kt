package maryk.core.models.migration

import maryk.core.models.BaseDataModel
import maryk.core.models.IsStorableDataModel
import maryk.core.models.IsValueDataModel
import maryk.core.models.definitions.IsValuesDataModelDefinition
import maryk.lib.synchronizedIteration

/**
 * Check properties of data model against [storedDataModel]
 *
 * Properties available on both will be checked if they are compatible
 * Properties only on new model will be checked if they are not required since old values cannot
 * be present without migration.
 * Removed properties and existing reservations must remain reserved. Returns whether
 * additions, removals, relaxed requiredness or reservation changes require publishing the target schema.
 */
internal fun IsStorableDataModel<*>.checkProperties(
    storedDataModel: IsStorableDataModel<*>,
    checkedDataModelNames: MutableList<String>?,
    handleMigrationReason: (String) -> Unit
): Boolean {
    val targetMeta = this.Meta as? IsValuesDataModelDefinition
    val storedMeta = storedDataModel.Meta as? IsValuesDataModelDefinition
    val targetIndices = targetMeta?.reservedIndices.orEmpty().toSet()
    val storedIndices = storedMeta?.reservedIndices.orEmpty().toSet()
    val targetNames = targetMeta?.reservedNames.orEmpty().toSet()
    val storedNames = storedMeta?.reservedNames.orEmpty().toSet()
    var requiresPublication = targetIndices != storedIndices || targetNames != storedNames
    for (index in storedIndices - targetIndices) {
        handleMigrationReason("Previously reserved property index $index is no longer reserved in ${Meta.name}")
    }
    for (name in storedNames - targetNames) {
        handleMigrationReason("Previously reserved property name `$name` is no longer reserved in ${Meta.name}")
    }

    // Packed values have positional slots. Their field IDs are only present in the schema.
    if (this is IsValueDataModel<*, *> && storedDataModel is IsValueDataModel<*, *>) {
        val sourceSlots = storedDataModel.map { it.index }
        val targetSlots = map { it.index }
        if (sourceSlots != targetSlots) {
            handleMigrationReason("Packed field layout changed for ${Meta.name}: $sourceSlots -> $targetSlots")
        }
    }

    @Suppress("UNCHECKED_CAST")
    synchronizedIteration(
        (this as BaseDataModel<Any>).sortedBy { it.index }.iterator(),
        (storedDataModel as BaseDataModel<Any>).sortedBy { it.index }.iterator(),
        { newValue, storedValue ->
            newValue.index compareTo storedValue.index
        },
        { newProp, storedProp ->
            // Publish the relaxed schema before writers can omit the field. Otherwise a
            // later rollback would compare against a stale required definition.
            if (storedProp.required && !newProp.required) requiresPublication = true
            newProp.compatibleWith(storedProp, checkedDataModelNames, handleMigrationReason)
        },
        { newProp ->
            requiresPublication = true
            if (newProp.required) {
                handleMigrationReason("Required property ${newProp.index}:${newProp.name}")
            }
        },
        { storedProp ->
            if (targetMeta != null) {
                requiresPublication = true
                if (storedProp.index !in targetIndices) {
                    handleMigrationReason("Property with index ${storedProp.index} is not present in new model. Please add it to `reservedIndices` or add back the property to avoid this exception.")
                }
                val allNames = storedProp.alternativeNames?.let { it + storedProp.name } ?: setOf(storedProp.name)
                if (!targetNames.containsAll(allNames)) {
                    handleMigrationReason("Property with name(s) `${allNames.joinToString()}` is not present in new model. Please add it to `reservedNames` or add back the property to avoid this exception.")
                }
            }
        }
    )
    return requiresPublication
}
