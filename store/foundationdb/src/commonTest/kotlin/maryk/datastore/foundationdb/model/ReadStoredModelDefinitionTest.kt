package maryk.datastore.foundationdb.model

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationConfiguration
import maryk.core.models.migration.MigrationOutcome
import maryk.core.properties.definitions.contextual.DataModelReference
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Version
import maryk.core.query.DefinitionsConversionContext
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.runBoundedIntegrationTest
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.test.models.ModelWithDependents
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class ReadStoredModelDefinitionTest {
    @Test
    fun readsStoredModelDefinitionAndDependentsIntoContext() = runTest {
        val dirPath = listOf("maryk", "test", "fdb-read-model", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to ModelWithDependents)
        )

        val conversionContext = DefinitionsConversionContext()
        val modelPrefix = dataStore.getTableDirs(1u).modelPrefix

        try {
            val storedDataModel = readStoredModelDefinition(dataStore.tc, modelPrefix, conversionContext)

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
    fun returnsNullWhenNoStoredDefinition() = runTest {
        val dirPath = listOf("maryk", "test", "fdb-read-model-missing", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to ModelWithDependents)
        )

        val modelPrefix = dataStore.getTableDirs(1u).modelPrefix

        dataStore.tc.run { tr ->
            tr.clear(packKey(modelPrefix, modelDefinitionKey))
            tr.clear(packKey(modelPrefix, modelDependentsDefinitionKey))
        }

        val conversionContext = DefinitionsConversionContext()

        try {
            val storedDataModel = readStoredModelDefinition(dataStore.tc, modelPrefix, conversionContext)
            assertNull(storedDataModel)
        } finally {
            dataStore.close()
        }
    }

    @Test
    fun replacingDefinitionWithoutDependentsClearsStaleDependentMetadata() = runTest {
        val dirPath = listOf("maryk", "test", "fdb-clear-stale-dependents", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to ModelWithDependents),
        )
        try {
            dataStore.close()
            val migratedDataStore = FoundationDBDataStore.open(
                keepAllVersions = true,
                fdbClusterFilePath = "fdb.cluster",
                directoryPath = dirPath,
                dataModelsById = mapOf(1u to ModelWithoutDependentsV2),
                migrationConfiguration = MigrationConfiguration(
                    migrationHandler = { MigrationOutcome.Success },
                ),
            )
            try {
                val modelPrefix = migratedDataStore.getTableDirs(1u).modelPrefix
                migratedDataStore.tc.run { transaction ->
                    assertNull(transaction.get(packKey(modelPrefix, modelDependentsDefinitionKey)).awaitResult())
                }
            } finally {
                migratedDataStore.close()
            }
        } finally {
            // The initial store may already be closed after its definition is written.
        }
    }

    @Test
    fun catalogueInspectionRejectsDefinitionUnderAnotherName(): Unit = runBoundedIntegrationTest {
        val path = listOf("maryk", "test", "mismatched-definition", Uuid.random().toString())
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = path,
            dataModelsById = mapOf(1u to SimpleMarykModel),
        )
        try {
            val prefix = store.getTableDirs(1u).modelPrefix
            val other = encodeModelDefinition(ModelWithDependents)
            store.tc.run { tr ->
                tr.set(packKey(prefix, modelDefinitionKey), other.model)
                tr.set(packKey(prefix, modelDependentsDefinitionKey), requireNotNull(other.dependents))
            }
        } finally {
            store.close()
        }
        assertFailsWith<StorageException> { readStoredModelDefinitionsFromDirectory("fdb.cluster", path) }
    }

    @Test
    fun readsStoredModelDefinitionsFromDirectoryWithoutConfiguredMap() = runTest {
        val dirPath = listOf("maryk", "test", "fdb-read-model-from-directory", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(
                1u to ModelWithDependents,
                2u to SimpleMarykModel,
            )
        )

        val storedNames = dataStore.readStoredModelNamesById()
        assertFalse(storedNames.isEmpty())
        assertEquals(ModelWithDependents.Meta.name, storedNames[1u])
        assertEquals(SimpleMarykModel.Meta.name, storedNames[2u])

        dataStore.close()

        val storedModels = readStoredModelDefinitionsFromDirectory(
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
        )

        assertEquals(setOf(1u, 2u), storedModels.keys)
        assertEquals(ModelWithDependents.Meta.name, storedModels[1u]?.Meta?.name)
        assertEquals(SimpleMarykModel.Meta.name, storedModels[2u]?.Meta?.name)
    }

    @Test
    fun discoversHistorySettingWithoutOpeningOrChangingTheStore() = runBoundedIntegrationTest {
        for (history in listOf(false, true)) {
            val path = listOf("maryk", "test", "fdb-discover-history", Uuid.random().toString())
            FoundationDBDataStore.open(
                keepAllVersions = history,
                fdbClusterFilePath = "fdb.cluster",
                directoryPath = path,
                dataModelsById = mapOf(1u to SimpleMarykModel),
            ).close()
            assertEquals(history, detectStoredKeepAllVersions(
                "fdb.cluster", path, listOf(SimpleMarykModel.Meta.name)))
        }
    }

    @Test
    fun historyDiscoveryReturnsUnknownForMissingModelsOrDirectories() = runBoundedIntegrationTest {
        val missing = listOf("maryk", "test", "missing-history", Uuid.random().toString())
        assertNull(detectStoredKeepAllVersions("fdb.cluster", missing, emptyList()))
        assertNull(detectStoredKeepAllVersions("fdb.cluster", missing, listOf(SimpleMarykModel.Meta.name)))
    }

    @Test
    fun rejectsVersionWithTrailingBytesOrWrongSchemaVersion() = runTest {
        val models = mapOf(1u to SimpleMarykModel)
        val version = SimpleMarykModel.Meta.version.toByteArray()
        for (invalid in listOf(version + byteArrayOf(0), version.copyOf().also { it[0] = (it[0] + 1).toByte() })) {
            val path = listOf("maryk", "test", "inconsistent-version", Uuid.random().toString())
            suspend fun open() = FoundationDBDataStore.open(
                fdbClusterFilePath = "fdb.cluster", directoryPath = path, dataModelsById = models,
            )
            val store = open()
            try {
                val prefix = store.getTableDirs(1u).modelPrefix
                store.tc.run { it.set(packKey(prefix, modelVersionKey), invalid) }
            } finally {
                store.close()
            }
            assertFailsWith<StorageException> { open().close() }
        }
    }

    @Test
    fun rejectsInvalidStoredVersionMetadata() = runTest {
        val dirPath = listOf("maryk", "test", "fdb-read-model-invalid-version", Uuid.random().toString())
        val dataStore = FoundationDBDataStore.open(
            keepAllVersions = true,
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
            dataModelsById = mapOf(1u to ModelWithDependents)
        )

        val modelPrefix = dataStore.getTableDirs(1u).modelPrefix
        dataStore.tc.run { tr ->
            tr.set(packKey(modelPrefix, modelVersionKey), byteArrayOf(1))
        }
        dataStore.close()

        assertFailsWith<StorageException> {
            FoundationDBDataStore.open(
                keepAllVersions = true,
                fdbClusterFilePath = "fdb.cluster",
                directoryPath = dirPath,
                dataModelsById = mapOf(1u to ModelWithDependents)
            )
        }
    }

    @Test
    fun returnsEmptyWhenDirectoryTreeMissing() = runTest {
        val dirPath = listOf("maryk", "test", "fdb-read-model-missing-root", Uuid.random().toString())

        val storedModels = readStoredModelDefinitionsFromDirectory(
            fdbClusterFilePath = "fdb.cluster",
            directoryPath = dirPath,
        )

        assertTrue(storedModels.isEmpty())
    }
}

private object ModelWithoutDependentsV2 : RootDataModel<ModelWithoutDependentsV2>(
    name = "ModelWithDependents",
    version = Version(2),
) {
    val value by string(index = 1u)
}
