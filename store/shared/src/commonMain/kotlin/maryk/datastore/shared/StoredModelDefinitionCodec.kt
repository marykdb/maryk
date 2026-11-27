package maryk.datastore.shared

import maryk.core.definitions.Definitions
import maryk.core.definitions.MarykPrimitive
import maryk.core.definitions.PrimitiveType
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.StorageFormat
import maryk.core.models.migration.readLegacyTransportStorage
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.protobuf.WriteCache
import maryk.core.query.DefinitionsConversionContext
import maryk.core.query.StorageDefinitionsConversionContext
import maryk.datastore.shared.migration.decodeStorageFormat

/** The stored root and its dependency bundle use the same codec marker. */
data class StoredModelDefinitionBytes(val model: ByteArray, val dependents: ByteArray?) {
    fun decode(
        conversionContext: DefinitionsConversionContext,
        schemaStamp: ByteArray?,
        storeFormat: Int = StorageFormat.CURRENT,
    ): RootDataModel<*> {
        val schemaFormat = decodeStorageFormat(schemaStamp)
        if (storeFormat == StorageFormat.CURRENT && schemaFormat != StorageFormat.CURRENT) {
            throw MigrationException("A current-format store contains a schema without a current codec marker. Recover from a consistent snapshot before opening.")
        }

        // Resolve recursive references within this pair before exposing them to other roots.
        val storedContext = conversionContext as? StoredModelDefinitionsContext
        val sourceContext = storedContext?.newSourcePairContext() ?: StorageDefinitionsConversionContext()
        fun readPair(): RootDataModel<*> {
            val dependencies = dependents?.let { bytes ->
                var offset = 0
                Definitions.Serializer.readProtoBuf(bytes.size, { bytes[offset++] }, sourceContext).toDataObject().definitions
            }.orEmpty()
            val rejectConflict: (String) -> Nothing = { name ->
                throw MigrationException("Stored schema contains incompatible definitions named $name. Recover the original definitions before opening.")
            }
            dependencies.requireUnambiguousStorageDefinitions(rejectConflict)
            var offset = 0
            val root = RootDataModel.Model.Serializer.readProtoBuf(model.size, { model[offset++] }, sourceContext).toDataObject()
            if (dependencies.any { it.Meta.name == root.Meta.name }) {
                (dependencies + listOf<MarykPrimitive>(root)).requireUnambiguousStorageDefinitions(rejectConflict)
            }
            return root
        }
        val root = if (schemaFormat == StorageFormat.LEGACY) {
            sourceContext.readLegacyTransportStorage(::readPair)
        } else readPair()
        sourceContext.dataModels[root.Meta.name] = DataModelReference(root)
        conversionContext.dataModels.putAll(sourceContext.dataModels)
        conversionContext.enums.putAll(sourceContext.enums)
        conversionContext.typeEnums.putAll(sourceContext.typeEnums)
        storedContext?.registerSourceRoot(root)
        return root
    }
}

fun encodeStoredModelDefinition(dataModel: IsRootDataModel): StoredModelDefinitionBytes {
    val dependencies = dataModel.validatedStorageDependencies()
    val context = StorageDefinitionsConversionContext()
    val root = dataModel as RootDataModel<*>
    val rootCache = WriteCache()
    val rootSize = RootDataModel.Model.Serializer.calculateObjectProtoBufLength(root, rootCache, context)
    val rootBytes = ByteArray(rootSize).also { bytes ->
        var offset = 0
        RootDataModel.Model.Serializer.writeObjectProtoBuf(root, rootCache, { bytes[offset++] = it }, context)
    }
    val dependentsBytes = if (dependencies.isEmpty()) null else {
        val definitions = Definitions(dependencies)
        val cache = WriteCache()
        val size = Definitions.Serializer.calculateObjectProtoBufLength(definitions, cache, context)
        ByteArray(size).also { bytes ->
            var offset = 0
            Definitions.Serializer.writeObjectProtoBuf(definitions, cache, { bytes[offset++] = it }, context)
        }
    }
    return StoredModelDefinitionBytes(rootBytes, dependentsBytes)
}


/** A stored root and its dependencies resolve names within one persisted bundle. */
internal fun IsRootDataModel.validatedStorageDependencies(): List<MarykPrimitive> {
    val dependencies = mutableListOf<MarykPrimitive>().also(::getAllDependencies)
    (dependencies + listOfNotNull(this as? MarykPrimitive)).requireUnambiguousStorageDefinitions { name ->
        throw StorageException("Model ${Meta.name} contains incompatible definitions named $name. Assign distinct names before storing its schema.")
    }
    return dependencies
}

private fun List<MarykPrimitive>.requireUnambiguousStorageDefinitions(rejectConflict: (String) -> Nothing) {
    val definitionsByName = mutableMapOf<Pair<PrimitiveType, String>, MarykPrimitive>()
    for (definition in this) {
        val namespace = when (definition.Meta.primitiveType) {
            PrimitiveType.EnumDefinition -> PrimitiveType.EnumDefinition
            PrimitiveType.TypeDefinition -> PrimitiveType.TypeDefinition
            else -> PrimitiveType.Model
        }
        val name = definition.Meta.name
        val existing = definitionsByName.getOrPut(namespace to name) { definition }
        if (existing !== definition && !existing.toStorageDefinitionBytes().contentEquals(definition.toStorageDefinitionBytes())) {
            rejectConflict(name)
        }
    }
}

private fun MarykPrimitive.toStorageDefinitionBytes(): ByteArray {
    val definitions = Definitions(this)
    val context = StorageDefinitionsConversionContext()
    val cache = WriteCache()
    val serializer = Definitions.Serializer
    return ByteArray(serializer.calculateObjectProtoBufLength(definitions, cache, context)).also { bytes ->
        var offset = 0
        serializer.writeObjectProtoBuf(definitions, cache, { bytes[offset++] = it }, context)
    }
}
