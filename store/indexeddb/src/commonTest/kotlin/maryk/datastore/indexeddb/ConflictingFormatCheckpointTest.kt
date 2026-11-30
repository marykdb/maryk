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
import kotlin.test.assertNotNull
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
    fun duplicateSourceBindingsCannotPublishTheStorageFormat() = runTest {
        installIndexedDbForTests()
        val name = "duplicate-source-model-${Random.nextInt()}"
        val originalDefinitionKey = byteArrayOf(3, 0, 0, 0, 1)
        val duplicateDefinitionKey = byteArrayOf(3, 0, 0, 0, 2)
        val originalFormatKey = sourceSchemaFormatMetadataKey(1u)
        val duplicateFormatKey = sourceSchemaFormatMetadataKey(2u)
        suspend fun open() = IndexedDbDataStore.open(name, mapOf(1u to SimpleMarykModel))
        val source = open()
        val definition = try {
            val bytes = assertNotNull(source.byteStore.get("meta", originalDefinitionKey))
            source.byteStore.writeBatch(listOf(
                IndexedDbWriteOperation.Put("meta", duplicateDefinitionKey, bytes),
                IndexedDbWriteOperation.Delete("meta", originalFormatKey),
                IndexedDbWriteOperation.Delete("meta", StorageFormatMetadataKey),
            ))
            bytes
        } finally {
            source.close()
        }

        val failure = assertFailsWith<MigrationException> { open().close() }
        assertContains(failure.message.orEmpty(), "stored under IDs")
        val raw = openIndexedDbByteStore(name, setOf("meta"))
        try {
            assertNull(raw.get("meta", StorageFormatMetadataKey))
            assertNull(raw.get("meta", StorageFormatUpgradeStateKey))
            assertNull(raw.get("meta", originalFormatKey))
            assertNull(raw.get("meta", duplicateFormatKey))
            assertContentEquals(definition, raw.get("meta", originalDefinitionKey))
            assertContentEquals(definition, raw.get("meta", duplicateDefinitionKey))
            raw.delete("meta", duplicateDefinitionKey)
        } finally {
            raw.close()
        }
        open().close()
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
