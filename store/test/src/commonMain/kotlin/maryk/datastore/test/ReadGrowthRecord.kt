package maryk.datastore.test

import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.datastore.shared.DataStoreStateBackupChunk
import maryk.datastore.shared.DataStoreStateBackupManifest
import maryk.datastore.shared.DataStoreStateBackupOptions
import maryk.datastore.shared.DataStoreStateBackupWriter
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.backupState
import kotlin.test.assertEquals
import kotlin.test.assertTrue

object ReadGrowthRecord : RootDataModel<ReadGrowthRecord>(
    indexes = { listOf(ReadGrowthRecord.position.ref()) },
    minimumKeyScanByteRange = 0u,
) {
    val name by string(1u)
    val position by string(2u, final = true)
}

val allocationModels: Map<UInt, IsRootDataModel> = mapOf(1u to ReadGrowthRecord)

/** Consume each chunk immediately so the test itself never retains the archive. */
suspend fun assertBoundedStateBackup(store: IsDataStore, expected: Int, batchSize: Int) {
    var count = 0
    var completed = false
    store.backupState(object : DataStoreStateBackupWriter {
        override suspend fun begin(manifest: DataStoreStateBackupManifest) = Unit
        override suspend fun write(chunk: DataStoreStateBackupChunk) {
            assertTrue(chunk.records.size in 1..batchSize)
            count += chunk.records.size
        }
        override suspend fun complete() { completed = true }
    }, DataStoreStateBackupOptions(batchSize = batchSize.toUInt()))
    assertTrue(completed)
    assertEquals(expected, count)
}
