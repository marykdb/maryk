package maryk.datastore.rocksdb.model

import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.StorageFormat
import maryk.datastore.rocksdb.metadata.ModelMeta
import maryk.datastore.shared.StoredModelDefinitionBytes
import maryk.datastore.shared.encodeStoredModelDefinition
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.RocksDB
import maryk.rocksdb.WriteBatch
import maryk.rocksdb.WriteOptions

fun storeModelDefinition(
    rocksDB: RocksDB,
    modelMetas: MutableMap<UInt, ModelMeta>,
    modelId: UInt,
    modelColumnFamily: ColumnFamilyHandle,
    dataModel: IsRootDataModel,
) = storeModelDefinition(rocksDB, modelMetas, modelId, modelColumnFamily, dataModel, secondaryIndexCoverage = null)

internal fun storeModelDefinition(
    rocksDB: RocksDB,
    modelMetas: MutableMap<UInt, ModelMeta>,
    modelId: UInt,
    modelColumnFamily: ColumnFamilyHandle,
    dataModel: IsRootDataModel,
    secondaryIndexCoverage: ByteArray?,
) {
    val definition = encodeStoredModelDefinition(dataModel)

    WriteBatch().use { batch ->
        batch.put(modelColumnFamily, modelNameKey, dataModel.Meta.name.encodeToByteArray())
        batch.put(modelColumnFamily, modelVersionKey, dataModel.Meta.version.toByteArray())
        batch.putStoredDefinition(modelColumnFamily, definition)
        batch.delete(modelColumnFamily, modelInitializationSchemaKey)
        batch.delete(modelColumnFamily, modelInitializationNameKey)
        batch.delete(modelColumnFamily, modelInitializationWithoutHandlerKey)
        batch.delete(modelColumnFamily, modelIndexTransitionKey)
        secondaryIndexCoverage?.let { batch.put(modelColumnFamily, modelSecondaryIndexCoverageKey, it) }
        WriteOptions().use { writeOptions ->
            rocksDB.write(writeOptions, batch)
        }
    }

    modelMetas[modelId] = ModelMeta(
        name = dataModel.Meta.name,
        keySize = dataModel.Meta.keyByteSize
    )
}

/** Rewrite source schemas without publishing application schema changes. */
internal fun rewriteStoredModelDefinition(
    rocksDB: RocksDB,
    modelColumnFamily: ColumnFamilyHandle,
    dataModel: IsRootDataModel,
) {
    val definition = encodeStoredModelDefinition(dataModel)
    WriteBatch().use { batch ->
        batch.putStoredDefinition(modelColumnFamily, definition)
        WriteOptions().use { writeOptions -> rocksDB.write(writeOptions, batch) }
    }
}

private fun WriteBatch.putStoredDefinition(family: ColumnFamilyHandle, definition: StoredModelDefinitionBytes) {
    put(family, modelDefinitionKey, definition.model)
    val dependents = definition.dependents
    if (dependents == null) delete(family, modelDependentsDefinitionKey)
    else put(family, modelDependentsDefinitionKey, dependents)
    put(family, modelStorageFormatKey, StorageFormat.CURRENT.toString().encodeToByteArray())
}
