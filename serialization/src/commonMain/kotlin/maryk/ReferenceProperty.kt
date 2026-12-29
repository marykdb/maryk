package maryk

import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.ReferenceDefinition
import maryk.core.properties.types.Key

/** A typed native key in a serializable model. Resolve the root lazily for cyclic schemas. */
open class MarykReference<D : IsRootDataModel>(
    required: Boolean = true, final: Boolean = false, target: () -> D
) : MarykType<Key<D>>(ReferenceDefinition(required = required, final = final, dataModel = target))

/** For an existing wire model that exposes the key as a string. */
fun <D : IsRootDataModel> referenceStorage(
    required: Boolean = true, final: Boolean = false, target: () -> D
): StorageType<String, Key<D>> {
    val definition = ReferenceDefinition(required = required, final = final, dataModel = target)
    return storageType(definition, { definition.dataModel.key(it) }, { it.toString() })
}
