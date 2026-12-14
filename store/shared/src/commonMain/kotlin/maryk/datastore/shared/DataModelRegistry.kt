package maryk.datastore.shared

import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.IsValuesDataModel
import maryk.core.models.migration.requireCurrentIndexFormats
import maryk.core.properties.definitions.IsCollectionDefinition
import maryk.core.properties.definitions.IsEmbeddedValuesDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsMultiTypeDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.hasSameIndexEncodingAs
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.enum.MultiTypeEnum
import maryk.lib.bytes.calculateUTF8ByteLength

internal data class DataModelRegistry(
    val dataModelsById: Map<UInt, IsRootDataModel>,
    val dataModelIdsByString: Map<String, UInt>,
)

internal fun DataModelRegistry.getDataModelId(dataModel: IsRootDataModel): UInt {
    val dataModelId = dataModelIdsByString[dataModel.Meta.name]
        ?: throw StorageException("DataStore not found ${dataModel.Meta.name}")
    val registeredModel = dataModelsById.getValue(dataModelId)
    if (registeredModel !== dataModel) {
        throw StorageException("DataStore model ${dataModel.Meta.name} does not match the registered definition")
    }
    return dataModelId
}

/** Root names must survive both UTF-8 encoding and line-oriented store metadata. */
fun String.isPersistableModelName(): Boolean {
    if (isBlank() || '\r' in this || '\n' in this) return false
    return try {
        calculateUTF8ByteLength() > 0
    } catch (_: IllegalArgumentException) {
        false
    }
}

internal fun validatedDataModelRegistry(
    suppliedDataModelsById: Map<UInt, IsRootDataModel>,
): DataModelRegistry {
    val dataModelsById = buildMap { putAll(suppliedDataModelsById) }

    if (0u in dataModelsById) {
        throw StorageException("Model ID 0 is reserved for metadata and cannot be used")
    }

    dataModelsById.forEach { (id, model) ->
        if (!model.Meta.name.isPersistableModelName()) {
            throw StorageException("Data model with ID $id has an invalid or blank name")
        }
        model.checkModel()
        model.requireCurrentIndexFormats()
        model.validatedStorageDependencies().filterIsInstance<IsValuesDataModel>().forEach { it.checkModel() }
    }

    val duplicateNames = dataModelsById.entries
        .groupBy(keySelector = { it.value.Meta.name }, valueTransform = { it.key })
        .filterValues { it.size > 1 }
    if (duplicateNames.isNotEmpty()) {
        val conflicts = duplicateNames.entries
            .sortedBy { it.key }
            .joinToString("; ") { (name, ids) ->
                "$name uses IDs ${ids.sorted().joinToString()}"
            }
        throw StorageException("Duplicate data model names: $conflicts")
    }

    return DataModelRegistry(
        dataModelsById = dataModelsById,
        dataModelIdsByString = buildMap {
            for ((id, model) in dataModelsById) put(model.Meta.name, id)
        },
    )
}

/** Version-only checks also detect an encoding change under a stable descriptor. */
fun IsRootDataModel.hasSameStorageDescriptors(stored: IsRootDataModel): Boolean {
    if (!Meta.keyDefinition.hasSameIndexEncodingAs(stored.Meta.keyDefinition)) return false
    val previous = stored.Meta.indexes.orEmpty().associateBy { it.referenceStorageByteArray }
    val current = Meta.indexes.orEmpty().associateBy { it.referenceStorageByteArray }
    return current.keys == previous.keys && current.all { (descriptor, index) ->
        index.hasSameIndexEncodingAs(previous.getValue(descriptor))
    }
}

/** Unique set member encoding requires a property check even without a secondary index. */
fun IsRootDataModel.canUseVersionOnlySchemaCheck(stored: IsRootDataModel): Boolean =
    hasSameStorageDescriptors(stored) &&
        !hasCanonicalUniqueSets(mutableSetOf()) && !stored.hasCanonicalUniqueSets(mutableSetOf())

private fun IsValuesDataModel.hasCanonicalUniqueSets(visited: MutableSet<IsValuesDataModel>): Boolean =
    visited.add(this) && any { it.definition.hasCanonicalUniqueSets(visited) }

private fun IsPropertyDefinition<*>.hasCanonicalUniqueSets(visited: MutableSet<IsValuesDataModel>): Boolean = when (this) {
    is IsDefinitionWrapper<*, *, *, *> -> definition.hasCanonicalUniqueSets(visited)
    is IsEmbeddedValuesDefinition<*, *> -> dataModel.hasCanonicalUniqueSets(visited)
    is IsMapDefinition<*, *, *> -> valueDefinition.hasCanonicalUniqueSets(visited)
    is IsSetDefinition<*, *> -> canonicalUniqueMembers || valueDefinition.hasCanonicalUniqueSets(visited)
    is IsCollectionDefinition<*, *, *, *> -> valueDefinition.hasCanonicalUniqueSets(visited)
    is IsMultiTypeDefinition<*, *, *> -> typeEnum.cases().any {
        (it as MultiTypeEnum<*>).definition?.hasCanonicalUniqueSets(visited) == true
    }
    else -> false
}

/** Both removed descriptors and replacements need their old physical rows cleared. */
fun IsRootDataModel.retiredSecondaryIndexesFrom(stored: IsRootDataModel): List<IsIndexable> {
    val current = Meta.indexes.orEmpty().associateBy { it.referenceStorageByteArray }
    return stored.Meta.indexes.orEmpty().filter { previous ->
        current[previous.referenceStorageByteArray]?.hasSameIndexEncodingAs(previous) != true
    }
}
