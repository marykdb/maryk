package maryk.datastore.rocksdb.model

import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.rocksdb.RocksDBBlockCache
import maryk.datastore.rocksdb.TableType
import maryk.datastore.rocksdb.metadata.readMetaFile
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.StoredModelDefinitionsContext
import maryk.datastore.shared.StoredModelDefinitionBytes
import maryk.datastore.shared.loadStoredModelDefinitions
import maryk.datastore.shared.isPersistableModelName
import maryk.datastore.shared.migration.StorageMaintenanceMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.datastore.shared.migration.decodeStorageFormat
import maryk.rocksdb.ColumnFamilyDescriptor
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.DBOptions
import maryk.rocksdb.Options
import maryk.rocksdb.RocksDB
import maryk.rocksdb.withSnapshot
import maryk.rocksdb.listColumnFamilies
import maryk.rocksdb.openRocksDB

/**
 * Open an existing RocksDB at [path], discover its column families, and read all stored model
 * definitions by id. Returns a map of id -> RootDataModel. All handles and the DB are closed before return.
 */
fun readStoredModelDefinitionsFromPath(
    path: String,
    listOptions: Options? = null,
    dbOptions: DBOptions? = null,
): Map<UInt, RootDataModel<*>> = inspectStoredRocksDbCatalog(path, listOptions, dbOptions).modelsById

data class StoredRocksDbCatalog(
    val modelsById: Map<UInt, RootDataModel<*>>,
    val modelsWithFullHistory: Set<UInt>,
    val modelsWithUpdateHistoryIndex: Set<UInt>,
)

/** Read the stored schemas, retained-history layout, and update-history indexes with verified coverage. */
fun inspectStoredRocksDbCatalog(
    path: String,
    listOptions: Options? = null,
    dbOptions: DBOptions? = null,
): StoredRocksDbCatalog {
    val effectiveListOptions = listOptions ?: Options()
    val effectiveDbOptions = dbOptions ?: DBOptions()

    try {
        val listedNames = listColumnFamilies(effectiveListOptions, path)
        if (listedNames.isEmpty()) return StoredRocksDbCatalog(emptyMap(), emptySet(), emptySet())

        val metas = readMetaFile(path)

        val defaultName = "default".encodeToByteArray()
        val cfNames = buildList {
            listedNames.firstOrNull { it.contentEquals(defaultName) }?.let { add(it) }
            listedNames.forEach { if (!it.contentEquals(defaultName)) add(it) }
        }

        // Validate the full physical name before allocating native descriptors.
        for (name in cfNames) {
            val type = TableType.entries.firstOrNull { it.byte == name.firstOrNull() } ?: continue
            val _ = type.readModelId(name)
        }
        val keySizesById = metas.mapValues { it.value.keySize }
        val blockCache = RocksDBBlockCache()

        val descriptors = cfNames.map { name ->
            val type = TableType.entries.firstOrNull { it.byte == name.firstOrNull() }
            val options = when (type) {
                TableType.HistoricTable,
                TableType.HistoricIndex,
                TableType.HistoricUnique -> {
                    val id = type.readModelId(name)
                    val keySize = keySizesById[id] ?: 0
                    blockCache.createVersionedColumnFamilyOptions(keySize)
                }
                else -> blockCache.createColumnFamilyOptions()
            }
            ColumnFamilyDescriptor(name, options)
        }
        val handles = mutableListOf<ColumnFamilyHandle>()
        val db = try {
            openRocksDB(effectiveDbOptions, path, descriptors, handles)
        } catch (throwable: Throwable) {
            blockCache.close()
            throw throwable
        }

        try {
            decodeStorageFormat(db.get(StorageFormatMetadataKey), db.get(StorageFormatUpgradeStateKey))
            val storedNamesById = metas.mapValues { it.value.name }

            val conversionContext = StoredModelDefinitionsContext()
            val modelHandles = cfNames.mapIndexedNotNull { index, name ->
                if (name.isEmpty() || name[0] != TableType.Model.byte) return@mapIndexedNotNull null
                val id = TableType.Model.readModelId(name)
                id to handles[index]
            }
            val storedModelsByHandle = loadStoredModelDefinitions(modelHandles) { (_, handle) ->
                readStoredModelDefinition(db, handle, conversionContext)
            }
            val storedModelsById = storedModelsByHandle.mapKeys { (identity, _) -> identity.first }

            val discoveredNames = mutableSetOf<String>()
            for ((id, model) in storedModelsById) {
                if (!model.Meta.name.isPersistableModelName() || !discoveredNames.add(model.Meta.name)) {
                    throw StorageException("Invalid or duplicate stored model name for ID $id")
                }
                val meta = metas[id] ?: continue
                if (meta.name != model.Meta.name || meta.keySize != model.Meta.keyByteSize) {
                    throw StorageException("Stored definition disagrees with RocksDB metadata for model id $id")
                }
            }

            // If metadata exists, keep only ids present there (for consistency) but fall back to discovered ones otherwise
            val models = if (storedNamesById.isNotEmpty()) {
                storedModelsById.filterKeys { storedNamesById.containsKey(it) }
            } else {
                storedModelsById
            }
            val modelHandlesById = modelHandles.toMap()
            val historicModels = cfNames.modelIdsFor(TableType.HistoricTable).intersect(models.keys)
                .filterNotTo(mutableSetOf()) { id -> db.keyExists(modelHandlesById.getValue(id), modelHistoryGapKey) }
            // Disabled indexes retain their column families. Only verified coverage establishes an enabled index.
            val updateHistoryModels = cfNames.modelIdsFor(TableType.UpdateHistory).intersect(models.keys)
                .filterTo(mutableSetOf()) { id ->
                    val flags = db.get(modelHandlesById.getValue(id), StorageMaintenanceMetadataKey).currentStorageMaintenanceFlags()
                    flags and UPDATE_HISTORY_COVERAGE_VERIFIED != 0
                }
            return StoredRocksDbCatalog(models, historicModels, updateHistoryModels)
        } finally {
            handles.forEach { it.close() }
            db.close()
            blockCache.close()
        }
    } finally {
        if (listOptions == null) effectiveListOptions.close()
        if (dbOptions == null) effectiveDbOptions.close()
    }
}

private fun List<ByteArray>.modelIdsFor(type: TableType): Set<UInt> = mapNotNullTo(mutableSetOf()) { name ->
    if (name.firstOrNull() == type.byte) type.readModelId(name) else null
}

fun readStoredModelDefinition(
    rocksDB: RocksDB,
    modelColumnFamily: ColumnFamilyHandle,
    conversionContext: DefinitionsConversionContext,
): RootDataModel<*>? = rocksDB.withSnapshot { readOptions ->
    val storedDefinitions = rocksDB.multiGetAsList(
        readOptions,
        listOf(modelColumnFamily, modelColumnFamily),
        listOf(modelDependentsDefinitionKey, modelDefinitionKey)
    )
    val modelBytes = storedDefinitions[1] ?: return@withSnapshot null
    val schemaStamp = rocksDB.get(modelColumnFamily, readOptions, modelStorageFormatKey)
    val storeFormat = decodeStorageFormat(rocksDB.get(readOptions, StorageFormatMetadataKey), rocksDB.get(readOptions, StorageFormatUpgradeStateKey))
    StoredModelDefinitionBytes(modelBytes, storedDefinitions[0]).decode(conversionContext, schemaStamp, storeFormat)
}
