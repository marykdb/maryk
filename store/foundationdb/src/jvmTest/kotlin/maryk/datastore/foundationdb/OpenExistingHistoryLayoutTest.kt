package maryk.datastore.foundationdb

import kotlinx.coroutines.runBlocking
import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.foundationdb.model.modelUpdateHistoryCoverageKey
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class OpenExistingHistoryLayoutTest {
    @Test
    fun preservesTheIndexOfAnAlreadyOpenStore() = runBlocking {
        val model = SimpleMarykModel
        val models = mapOf(1u to model)
        val directory = listOf("maryk", "existing-indexed-history", Uuid.random().toString())
        val owner = FoundationDBDataStore.open(
            keepUpdateHistoryIndex = true,
            directoryPath = directory,
            dataModelsById = models,
        )
        try {
            val original = model.create { value with "haha-original" }
            val key = model.key(original)
            assertIs<AddSuccess<*>>(owner.execute(model.add(key to original)).statuses.single())
            val existing = FoundationDBDataStore.openExisting(directoryPath = directory, dataModelsById = models)
            try {
                assertTrue(existing.keepAllVersions)
                assertTrue(existing.keepUpdateHistoryIndex)
                assertEquals(original, existing.execute(model.get(key)).values.single().values)
                assertEquals(original, owner.execute(model.get(key)).values.single().values)
            } finally {
                existing.close()
            }
        } finally {
            owner.close()
        }
    }

    @Test
    fun keepsAnIndexDisabledWhenItsDirectoryRemains() = runBlocking {
        val models = mapOf(1u to SimpleMarykModel)
        val directory = listOf("maryk", "existing-disabled-history-index", Uuid.random().toString())
        FoundationDBDataStore.open(
            keepUpdateHistoryIndex = true,
            directoryPath = directory,
            dataModelsById = models,
        ).close()
        FoundationDBDataStore.open(
            keepUpdateHistoryIndex = false,
            directoryPath = directory,
            dataModelsById = models,
        ).close()

        val existing = FoundationDBDataStore.openExisting(directoryPath = directory, dataModelsById = models)
        try {
            assertTrue(existing.keepAllVersions)
            assertFalse(existing.keepUpdateHistoryIndex)
        } finally {
            existing.close()
        }
    }

    @Test
    fun refusesToOpenAnIndexWhileAnotherOwnerRebuildsIt() = runBlocking {
        val models = mapOf(1u to SimpleMarykModel)
        val directory = listOf("maryk", "existing-rebuilding-history-index", Uuid.random().toString())
        val owner = FoundationDBDataStore.open(
            keepUpdateHistoryIndex = true,
            directoryPath = directory,
            dataModelsById = models,
        )
        try {
            val key = packKey(owner.getTableDirs(1u).modelPrefix, modelUpdateHistoryCoverageKey)
            val buildToken = Uuid.random().toByteArray()
            owner.runTransaction { it.set(key, buildToken) }

            val error = assertFailsWith<StorageException> {
                FoundationDBDataStore.openExisting(directoryPath = directory, dataModelsById = models)
            }
            assertTrue(error.message.orEmpty().contains("rebuilding"))
            assertContentEquals(buildToken, owner.runTransaction { it.get(key).awaitResult() })
        } finally {
            owner.close()
        }
    }
}
