package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.migration.MigrationException
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConflictingFormatCheckpointTest {
    @Test
    fun unmarkedRetainedRowsRequireTheirSourceSchemaEvenWhenTheirModelIsNotConfigured() = runTest {
        installIndexedDbForTests()
        val name = "unmarked-retained-rows-${Random.nextInt()}"
        val key = byteArrayOf(1)
        val value = byteArrayOf(2)
        openIndexedDbByteStore(name, setOf("t:17")).let { raw ->
            try { raw.put("t:17", key, value) } finally { raw.close() }
        }
        val failure = assertFailsWith<MigrationException> {
            IndexedDbDataStore.open(name, mapOf(1u to SimpleMarykModel)).close()
        }
        assertContains(failure.message.orEmpty(), "source schema")
        openIndexedDbByteStore(name, setOf("t:17", "meta")).let { raw ->
            try {
                assertNull(raw.get("meta", StorageFormatMetadataKey))
                assertContentEquals(value, raw.get("t:17", key))
            } finally { raw.close() }
        }
    }

    @Test
    fun currentFormatDoesNotIgnoreAnUnfinishedCheckpointOnReopen() = runTest {
        installIndexedDbForTests()
        val name = "conflicting-format-checkpoint-${Random.nextInt()}"
        suspend fun open() = IndexedDbDataStore.open(name, mapOf(1u to SimpleMarykModel))
        val store = open()
        try {
            store.byteStore.put("meta", StorageFormatUpgradeStateKey, byteArrayOf(1))
        } finally {
            store.close()
        }
        assertFailsWith<MigrationException> { open().close() }
    }
}
