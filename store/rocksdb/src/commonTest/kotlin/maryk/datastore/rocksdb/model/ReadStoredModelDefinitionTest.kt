package maryk.datastore.rocksdb.model

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.query.DefinitionsConversionContext
import maryk.createTestDBFolder
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.TableType
import maryk.datastore.rocksdb.metadata.ModelMeta
import maryk.datastore.rocksdb.metadata.readMetaFile
import maryk.datastore.rocksdb.metadata.writeMetaFile
import maryk.deleteFolder
import maryk.rocksdb.WriteBatch
import maryk.rocksdb.WriteOptions
import maryk.test.models.ModelWithDependents
import maryk.test.models.SimpleMarykModel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReadStoredModelDefinitionTest {
    private lateinit var dbPath: String

    @BeforeTest
    fun setUp() {
        dbPath = createTestDBFolder("read-model-definition")
    }

    @AfterTest
    fun tearDown() {
        deleteFolder(dbPath)
    }

    @Test
    fun readsStoredModelDefinitionAndDependentsIntoContext() = runTest {
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = dbPath,
            dataModelsById = mapOf(1u to ModelWithDependents)
        )

        val conversionContext = DefinitionsConversionContext()
        val columnFamilies = dataStore.getColumnFamilies(1u)

        try {
            val storedDataModel = readStoredModelDefinition(dataStore.db, columnFamilies.model, conversionContext)

            assertNotNull(storedDataModel)
            assertEquals(ModelWithDependents.Meta.name, storedDataModel.Meta.name)
            assertEquals(ModelWithDependents.Meta.version, storedDataModel.Meta.version)

            val reference = conversionContext.dataModels[ModelWithDependents.Meta.name] as? DataModelReference
            assertNotNull(reference)
            assertEquals(storedDataModel, reference.get())

            // Ensure dependent model definitions were hydrated into the context
            assertTrue(conversionContext.dataModels.keys.any { it != ModelWithDependents.Meta.name })
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun modelAndDependentsUseOneSnapshotDuringAtomicReplacement() = runTest {
        val store = RocksDBDataStore.open(relativePath = dbPath, dataModelsById = mapOf(1u to ModelWithDependents, 2u to SimpleMarykModel))
        try {
            val complex = store.getColumnFamilies(1u).model
            val target = store.getColumnFamilies(2u).model
            val simpleRoot = assertNotNull(store.db.get(target, modelDefinitionKey))
            val complexRoot = assertNotNull(store.db.get(complex, modelDefinitionKey))
            val complexDependents = assertNotNull(store.db.get(complex, modelDependentsDefinitionKey))
            val initialContext = DefinitionsConversionContext()
            readStoredModelDefinition(store.db, target, initialContext)
            val simpleNames = initialContext.dataModels.keys.toSet()
            val writer = async(Dispatchers.Default) {
                WriteOptions().use { options ->
                    repeat(1000) { index ->
                        WriteBatch().use { batch ->
                            if (index % 2 == 0) {
                                batch.put(target, modelDefinitionKey, complexRoot)
                                batch.put(target, modelDependentsDefinitionKey, complexDependents)
                            } else {
                                batch.put(target, modelDefinitionKey, simpleRoot)
                                batch.delete(target, modelDependentsDefinitionKey)
                            }
                            store.db.write(options, batch)
                        }
                    }
                }
            }
            try {
                repeat(500) {
                    val context = DefinitionsConversionContext()
                    val model = assertNotNull(readStoredModelDefinition(store.db, target, context))
                    when (model.Meta.name) {
                        SimpleMarykModel.Meta.name -> assertEquals(simpleNames, context.dataModels.keys)
                        ModelWithDependents.Meta.name -> assertTrue(context.dataModels.keys.any { it != model.Meta.name })
                        else -> error("Unexpected stored model ${model.Meta.name}")
                    }
                }
            } finally {
                writer.await()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun columnFamilyNamesMustEncodeExactlyOneNonzeroModelId() {
        for (type in TableType.entries) {
            for (id in listOf(1u, 127u, 128u, UInt.MAX_VALUE)) {
                val name = type.getName(id)
                assertEquals(id, type.readModelId(name))
                assertFailsWith<StorageException> { type.readModelId(name + byteArrayOf(0)) }
            }
            assertFailsWith<StorageException> { type.readModelId(type.getName(0u)) }
            assertFailsWith<StorageException> { type.readModelId(byteArrayOf(type.byte, 0x81.toByte(), 0)) }
        }
    }

    @Test
    fun catalogueInspectionRejectsMetadataForAnotherModel() = runTest {
        RocksDBDataStore.open(relativePath = dbPath, dataModelsById = mapOf(1u to SimpleMarykModel)).close()
        val actual = readMetaFile(dbPath).getValue(1u)
        for (wrong in listOf(actual.copy(name = "Other"), actual.copy(keySize = actual.keySize + 1))) {
            writeMetaFile(dbPath, mapOf(1u to wrong))
            assertFailsWith<StorageException> { readStoredModelDefinitionsFromPath(dbPath) }
        }
    }

    @Test
    fun readsStoredModelDefinitionsFromPath() = runTest {
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = dbPath,
            dataModelsById = mapOf(
                1u to ModelWithDependents,
                2u to SimpleMarykModel,
            )
        )

        // Ensure meta file is written with model info
        val storedNames = dataStore.readStoredModelNamesById()
        assertFalse(storedNames.isEmpty())

        dataStore.close()

        val metas = readMetaFile(dbPath)
        assertEquals(
            mapOf(
                1u to ModelMeta(ModelWithDependents.Meta.name, ModelWithDependents.Meta.keyByteSize),
                2u to ModelMeta(SimpleMarykModel.Meta.name, SimpleMarykModel.Meta.keyByteSize),
            ),
            metas
        )

        val storedModels = readStoredModelDefinitionsFromPath(dbPath)

        assertEquals(setOf(1u, 2u), storedModels.keys)
        assertEquals(ModelWithDependents.Meta.name, storedModels[1u]?.Meta?.name)
        assertEquals(SimpleMarykModel.Meta.name, storedModels[2u]?.Meta?.name)
    }

    @Test
    fun rejectsVersionWithTrailingBytesOrWrongSchemaVersion() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val version = SimpleMarykModel.Meta.version.toByteArray()
        for (invalid in listOf(version + byteArrayOf(0), version.copyOf().also { it[0] = (it[0] + 1).toByte() })) {
            val path = createTestDBFolder("inconsistent-version")
            suspend fun open() = RocksDBDataStore.open(relativePath = path, dataModelsById = models)
            try {
                val store = open()
                try {
                    store.db.put(store.getColumnFamilies(1u).model, modelVersionKey, invalid)
                } finally {
                    store.close()
                }
                assertFailsWith<StorageException> { open().close() }
            } finally {
                deleteFolder(path)
            }
        }
    }

    @Test
    fun rejectsInvalidStoredVersionMetadata() = runTest {
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = dbPath,
            dataModelsById = mapOf(1u to ModelWithDependents)
        )

        val columnFamilies = dataStore.getColumnFamilies(1u)
        dataStore.db.put(columnFamilies.model, modelVersionKey, byteArrayOf(1))
        dataStore.close()

        assertFailsWith<StorageException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = dbPath,
                dataModelsById = mapOf(1u to ModelWithDependents)
            )
        }
    }

    @Test
    fun rejectsPartialStoredModelMetadata() = runTest {
        val dataStore = RocksDBDataStore.open(
            keepAllVersions = true,
            relativePath = dbPath,
            dataModelsById = mapOf(1u to ModelWithDependents)
        )

        val columnFamilies = dataStore.getColumnFamilies(1u)
        dataStore.db.delete(columnFamilies.model, modelDefinitionKey)
        dataStore.close()

        assertFailsWith<StorageException> {
            RocksDBDataStore.open(
                keepAllVersions = true,
                relativePath = dbPath,
                dataModelsById = mapOf(1u to ModelWithDependents)
            )
        }
    }
}
