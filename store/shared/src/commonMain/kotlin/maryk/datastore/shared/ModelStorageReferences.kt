package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsTypedDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.IsEmbeddedObjectDefinition
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSimpleValueDefinition
import maryk.core.properties.definitions.ValueObjectDefinition
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.definitions.wrapper.IsSensitiveValueDefinitionWrapper
import maryk.core.properties.references.AnyPropertyReference
import maryk.datastore.shared.encryption.mayContainPropertyReference

/** Schema-derived prefixes; concrete collection entries are discovered from stored qualifiers. */
data class SensitiveModelReferences(
    val sensitiveReferences: List<ByteArray>,
    val sensitiveUniqueReferences: List<ByteArray>,
)

fun collectSensitiveReferences(modelId: UInt, dataModel: IsRootDataModel): SensitiveModelReferences {
    val sensitive = mutableListOf<ByteArray>()
    val unique = mutableListOf<ByteArray>()
    val checkedUnprotectedModels = mutableListOf<IsTypedDataModel<*>>()
    fun requireProtected(definitions: Iterable<IsPropertyDefinition<*>>) {
        val field = firstUnprotectedSensitiveField(definitions, checkedUnprotectedModels) ?: return
        throw RequestException(
            "Sensitive property ${field.name} in model ${dataModel.Meta.name} (modelId=$modelId) " +
                "cannot be stored inside a collection, variant or recursive embedded path"
        )
    }

    dataModel.forEachEmbeddedProperty(onRecursion = { requireProtected(it) }) { model, wrapper, reference ->
        if (wrapper is IsSensitiveValueDefinitionWrapper<*, *, *, *> && wrapper.sensitive) {
            val indexed = dataModel.Meta.keyDefinition.mayContainPropertyReference(reference) ||
                dataModel.Meta.indexes?.any { it.mayContainPropertyReference(reference) } == true
            if (indexed) {
                throw RequestException(
                    "Sensitive property ${model.Meta.name}.${wrapper.name} (modelId=$modelId) cannot be used in a key or index. Use explicit blind-index field"
                )
            }
            val bytes = reference.toStorageByteArray()
            sensitive += bytes
            if ((wrapper.definition as? IsComparableDefinition<*, *>)?.unique == true) unique += bytes
        }
        when (val definition = wrapper.definition) {
            is IsCollectionDefinition<*, *, *, *>, is IsMapDefinition<*, *, *>,
            is IsMultiTypeDefinition<*, *, *>, is IsEmbeddedObjectDefinition<*, *, *, *>,
            is ValueObjectDefinition<*, *> ->
                requireProtected(listOf(definition))
        }
    }
    return SensitiveModelReferences(sensitive, unique)
}

private fun firstUnprotectedSensitiveField(
    definitions: Iterable<IsPropertyDefinition<*>>,
    checkedModels: MutableList<IsTypedDataModel<*>>,
): IsSensitiveValueDefinitionWrapper<*, *, *, *>? {
    val pending = ArrayDeque<IsPropertyDefinition<*>>()
    pending.addAll(definitions)
    while (pending.isNotEmpty()) {
        when (val definition = pending.removeLast()) {
            is IsDefinitionWrapper<*, *, *, *> -> {
                if (definition is IsSensitiveValueDefinitionWrapper<*, *, *, *> && definition.sensitive) return definition
                pending.addLast(definition.definition)
            }
            is EmbeddedValuesDefinition<*> -> {
                val model = definition.dataModel
                if (checkedModels.none { it === model }) {
                    checkedModels.add(model)
                    pending.addAll(model)
                }
            }
            is IsEmbeddedObjectDefinition<*, *, *, *> -> {
                val model = definition.dataModel
                if (checkedModels.none { it === model }) {
                    checkedModels.add(model)
                    pending.addAll(model)
                }
            }
            is ValueObjectDefinition<*, *> -> {
                val model = definition.dataModel
                if (checkedModels.none { it === model }) {
                    checkedModels.add(model)
                    pending.addAll(model)
                }
            }
            is IsCollectionDefinition<*, *, *, *> -> pending.addLast(definition.valueDefinition)
            is IsMapDefinition<*, *, *> -> pending.addLast(definition.valueDefinition)
            is IsMultiTypeDefinition<*, *, *> -> definition.typeEnum.cases().forEach { type ->
                definition.definition(type.index)?.let(pending::addLast)
            }
        }
    }
    return null
}

fun collectUniqueReferences(dataModel: IsRootDataModel): List<ByteArray> = buildList {
    dataModel.forEachEmbeddedProperty { _, wrapper, reference ->
        if ((wrapper.definition as? IsComparableDefinition<*, *>)?.unique == true) add(reference.toStorageByteArray())
    }
}

/** Unknown or complex definitions retain the full uniqueness scan. */
fun IsRootDataModel.mayContainUniqueValues(): Boolean = any { it.definition.mayContainUniqueValues() }

/** Keep the complete root of each possible claim so ancestor changes remain visible. */
internal fun IsRootDataModel.uniqueOwnershipProjection() = graph { filter { it.definition.mayContainUniqueValues() } }

private fun IsPropertyDefinition<*>.mayContainUniqueValues(): Boolean = when (this) {
    is IsDefinitionWrapper<*, *, *, *> -> definition.mayContainUniqueValues()
    is IsSimpleValueDefinition<*, *> -> (this as? IsComparableDefinition<*, *>)?.unique == true
    is IsCollectionDefinition<*, *, *, *> ->
        valueDefinition !is IsSimpleValueDefinition<*, *> || valueDefinition.mayContainUniqueValues()
    is IsMapDefinition<*, *, *> ->
        valueDefinition !is IsSimpleValueDefinition<*, *> || valueDefinition.mayContainUniqueValues() ||
            (keyDefinition as? IsComparableDefinition<*, *>)?.unique == true
    else -> true
}

/** Retain declared order and stored descriptors which are no longer in the active schema. */
fun mergeUniqueReferences(declaredReferences: List<ByteArray>, storedReferences: List<ByteArray>): List<ByteArray> = buildList {
    addAll(declaredReferences)
    for (stored in storedReferences) if (none { it.contentEquals(stored) }) add(stored)
}

/** Track identity on the current path: reusing an embedded schema in another branch is valid. */
private fun IsValuesDataModel.forEachEmbeddedProperty(
    onRecursion: (IsValuesDataModel) -> Unit = {},
    visit: (IsValuesDataModel, IsDefinitionWrapper<*, *, *, *>, AnyPropertyReference) -> Unit,
) {
    val path = mutableListOf<IsValuesDataModel>()
    fun walk(model: IsValuesDataModel, parent: AnyPropertyReference?) {
        if (path.any { it === model }) {
            onRecursion(model)
            return
        }
        path += model
        try {
            for (wrapper in model) {
                val reference = wrapper.ref(parent)
                visit(model, wrapper, reference)
                val definition = wrapper.definition
                if (definition is EmbeddedValuesDefinition<*>) walk(definition.dataModel, reference)
            }
        } finally {
            path.removeAt(path.lastIndex)
        }
    }
    walk(this, null)
}
