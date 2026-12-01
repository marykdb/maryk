package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationException
import maryk.core.models.migration.StorageFormat
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Version
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class StartupModel(name: String) : RootDataModel<StartupModel>(name = name) {
    val label by string(1u)
}

private object StartupOriginal : RootDataModel<StartupOriginal>(name = "StartupOriginal", version = Version(1)) {
    val label by string(1u)
}

private object StartupUpdated : RootDataModel<StartupUpdated>(name = "StartupOriginal", version = Version(1, 1)) {
    val label by string(1u)
    val description by string(2u, required = false)
}

class StartupMetadataBatchTest {
    @Test
    fun coldStartupStillRejectsRetainedRowsBeyondTheFirstInventoryBatch() = runTest {
        installIndexedDbForTests()
        val stores = (1..33).map { "k:$it" }.toSet() + "meta"
        val marker = byteArrayOf(42)
        for (currentFormat in listOf(false, true)) {
            val database = "startup-metadata-unregistered-$currentFormat-${Random.nextInt()}"
            val raw = openIndexedDbByteStore(database, stores)
            try {
                raw.put("k:33", marker, marker)
                if (currentFormat) {
                    raw.put("meta", StorageFormatMetadataKey, StorageFormat.CURRENT.toString().encodeToByteArray())
                }
            } finally {
                raw.close()
            }

            val failure = assertFailsWith<MigrationException> {
                IndexedDbDataStore.open(database, mapOf(1u to StartupOriginal)).close()
            }
            assertTrue(failure.message.orEmpty().contains("model 33 has retained data"))
            val reopened = openIndexedDbByteStore(database, stores)
            try {
                assertContentEquals(marker, reopened.get("k:33", marker))
            } finally {
                reopened.close()
            }
        }
    }

    @Test
    fun pendingMigrationInSecondBatchStopsEarlierVersionHooks() = runTest {
        installIndexedDbForTests()
        val database = "startup-metadata-migration-${Random.nextInt()}"
        val models = (2u..33u).associateWith { StartupModel("StartupModel$it") }
        val store = IndexedDbDataStore.open(database, mapOf(1u to StartupOriginal) + models)
        try {
            store.byteStore.put("meta", migrationStateMetadataKey(33u), "malformed".encodeToByteArray())
        } finally {
            store.close()
        }

        var hookRan = false
        assertFailsWith<MigrationException> {
            IndexedDbDataStore.open(
                database, mapOf(1u to StartupUpdated) + models,
                versionUpdateHandler = { _, _, _ -> hookRan = true },
            ).close()
        }
        assertFalse(hookRan)
    }

    @Test
    fun indexCoverageIsReadAgainAfterAnEarlierVersionHook() = runTest {
        installIndexedDbForTests()
        val database = "startup-metadata-coverage-${Random.nextInt()}"
        val second = StartupModel("StartupSecond")
        IndexedDbDataStore.open(database, mapOf(1u to StartupOriginal, 2u to second)).close()
        val coverageKey = indexPublicationOperations(2u).first().key

        val reopened = IndexedDbDataStore.open(
            database, mapOf(1u to StartupUpdated, 2u to second),
            versionUpdateHandler = { store, _, _ -> store.byteStore.delete("meta", coverageKey) },
        )
        try {
            assertContentEquals(byteArrayOf(1), reopened.byteStore.get("meta", coverageKey))
        } finally {
            reopened.close()
        }
    }
}
