package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.models.migration.MigrationException
import maryk.core.properties.definitions.string
import maryk.core.query.requests.add
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.deleteFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RequiredFieldPublicationTest {
    private object Original : RootDataModel<Original>(name = "Entry") {
        val label by string(1u)
        val note by string(2u)
    }

    private object Relaxed : RootDataModel<Relaxed>(name = "Entry") {
        val label by string(1u)
        val note by string(2u, required = false)
    }

    @Test
    fun reopeningUsesThePublishedOptionalDefinition() = runTest {
        val path = createTestDBFolder("requiredFieldPublication")
        val original = mapOf(1u to Original)
        val relaxed = mapOf(1u to Relaxed)
        try {
            RocksDBDataStore.open(relativePath = path, dataModelsById = original).close()
            var publications = 0
            val store = RocksDBDataStore.open(
                relativePath = path,
                dataModelsById = relaxed,
                versionUpdateHandler = { _, _, _ -> publications++ }
            )
            try {
                val row = Relaxed.create { label with "no note" }
                assertIs<AddSuccess<*>>(store.execute(Relaxed.add(row)).statuses.single())
            } finally {
                store.close()
            }
            assertEquals(1, publications)
            RocksDBDataStore.open(
                relativePath = path,
                dataModelsById = relaxed,
                versionUpdateHandler = { _, _, _ -> error("Schema already published") }
            ).close()
            val failure = assertFailsWith<MigrationException> {
                RocksDBDataStore.open(relativePath = path, dataModelsById = original).close()
            }
            assertTrue(failure.message.orEmpty().contains("made required"))
            RocksDBDataStore.open(relativePath = path, dataModelsById = relaxed).close()
        } finally {
            deleteFolder(path)
        }
    }
}
