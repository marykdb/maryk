package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.migration.MigrationException
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.datastore.rocksdb.metadata.LEGACY_INDEX_KEY_FORMAT_VERSION
import maryk.datastore.rocksdb.metadata.readStoreMetaFile
import maryk.datastore.rocksdb.metadata.writeStoreMetaFile
import maryk.datastore.rocksdb.model.modelDefinitionKey
import maryk.datastore.rocksdb.processors.helpers.createIndexKey
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.deleteFolder
import maryk.test.models.ModelV1
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ConflictingFormatCheckpointTest {
    @Test
    fun retainedPhysicalModelMustParticipateInLegacyIndexRebuild() = runTest {
        val path = createTestDBFolder("omitted-retained-index-source")
        val model = ModelV1
        val present = mapOf(2u to SimpleMarykModel)
        val models = present + (1u to model)
        val text = "haha legacy source"
        val values = model.create { value with text }
        try {
            val source = RocksDBDataStore.open(relativePath = path, dataModelsById = models)
            val key = try {
                val added = assertIs<AddSuccess<ModelV1>>(source.execute(model.add(values)).statuses.single())
                val families = source.getColumnFamilies(1u)
                val index = model.Meta.indexes!!.single()
                val currentKey = createIndexKey(index.referenceStorageByteArray.bytes,
                    assertNotNull(index.toStorageByteArrayForIndex(values, added.key.bytes)))
                val indexValue = assertNotNull(source.db.get(families.index, currentKey))
                val payload = text.encodeToByteArray()
                val legacyKey = index.referenceStorageByteArray.bytes + payload + payload.size.toByte() + added.key.bytes
                source.db.delete(families.index, currentKey)
                source.db.put(families.index, legacyKey, indexValue)
                source.db.delete(source.transactionMetadataHandle, StorageFormatMetadataKey)
                added.key
            } finally {
                source.close()
            }

            val sidecar = readStoreMetaFile(path).let {
                it.copy(models = it.models - 1u, indexKeyFormatVersion = LEGACY_INDEX_KEY_FORMAT_VERSION)
            }
            writeStoreMetaFile(path, sidecar)
            val failure = assertFailsWith<MigrationException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = present).close()
            }
            assertContains(failure.message.orEmpty(), "all compatible source models")
            assertEquals(sidecar, readStoreMetaFile(path))

            val recovered = RocksDBDataStore.open(relativePath = path, dataModelsById = models)
            try {
                val result = recovered.execute(model.scan(where = Equals(model.value.ref() with text))).values.single()
                assertEquals(key, result.key)
                assertEquals(values, result.values)
            } finally {
                recovered.close()
            }
        } finally {
            deleteFolder(path)
        }
    }

    @Test
    fun cannotStampAStoreWithRetainedRowsAndAMissingSourceSchema() = runTest {
        val path = createTestDBFolder("missing-retained-source-schema")
        val model = SimpleMarykModel
        try {
            val source = RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to model), keepAllVersions = true)
            try {
                val values = model.create { value with "haha retained" }
                val added = assertIs<AddSuccess<SimpleMarykModel>>(source.execute(model.add(values)).statuses.single())
                val families = source.getColumnFamilies(1u)
                val valueKey = added.key.bytes + model.value.ref().toStorageByteArray()
                val original = assertNotNull(source.db.get(families.table, valueKey))
                val schema = assertNotNull(source.db.get(families.model, modelDefinitionKey))
                source.db.delete(families.model, modelDefinitionKey)
                source.db.delete(source.transactionMetadataHandle, StorageFormatMetadataKey)
                val meta = readStoreMetaFile(path)

                val failure = assertFailsWith<MigrationException> { source.upgradeRocksStorageFormat(path, meta) {} }
                assertContains(failure.message.orEmpty(), "source schema")
                assertNull(source.db.get(source.transactionMetadataHandle, StorageFormatMetadataKey))
                assertContentEquals(original, source.db.get(families.table, valueKey))

                source.db.put(families.model, modelDefinitionKey, schema)
                assertEquals(values, source.execute(model.get(added.key, toVersion = added.version)).values.single().values)
            } finally { source.close() }
        } finally { deleteFolder(path) }
    }

    @Test
    fun currentFormatDoesNotIgnoreAnUnfinishedCheckpointOnReopen() = runTest {
        val path = createTestDBFolder("conflicting-format-checkpoint")
        try {
            val store = RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to SimpleMarykModel))
            try {
                store.db.put(store.columnFamilyHandles.first(), StorageFormatUpgradeStateKey, byteArrayOf(1))
            } finally {
                store.close()
            }
            assertFailsWith<MigrationException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = mapOf(1u to SimpleMarykModel)).close()
            }
        } finally {
            deleteFolder(path)
        }
    }
}
