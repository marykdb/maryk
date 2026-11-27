package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.migration.MigrationException
import maryk.datastore.shared.migration.StorageFormatUpgradeStateKey
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.datastore.shared.migration.CurrentStorageFormatStamp
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.test.models.SimpleMarykModel
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertContentEquals

class ConflictingFormatCheckpointTest {
    @Test
    fun existingDirectoryWithoutFormatStampUpgradesDirectly() = runTest {
        val path = listOf("maryk", "missing-format-stamp-${Random.nextInt()}")
        suspend fun open() = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
            directoryPath = path, dataModelsById = mapOf(1u to SimpleMarykModel))
        val store = open()
        val key = store.storageFormatPrefix + StorageFormatMetadataKey
        try {
            store.tc.run { it.clear(key) }
        } finally { store.close() }
        val upgraded = open()
        try {
            assertContentEquals(CurrentStorageFormatStamp, upgraded.tc.run { it.get(key).awaitResult() })
        } finally { upgraded.close() }
    }

    @Test
    fun currentFormatDoesNotIgnoreAnUnfinishedCheckpointOnReopen() = runTest {
        val path = listOf("maryk", "conflicting-format-checkpoint-${Random.nextInt()}")
        suspend fun open() = FoundationDBDataStore.open(fdbClusterFilePath = "./fdb.cluster",
            directoryPath = path, dataModelsById = mapOf(1u to SimpleMarykModel))
        val store = open()
        try {
            store.tc.run { it.set(store.storageFormatPrefix + StorageFormatUpgradeStateKey, byteArrayOf(1)) }
        } finally {
            store.close()
        }
        assertFailsWith<MigrationException> { open().close() }
    }
}
