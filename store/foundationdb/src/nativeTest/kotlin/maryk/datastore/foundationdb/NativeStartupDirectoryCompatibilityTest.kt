package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.directory.DirectoryVersionException
import maryk.foundationdb.subspace.Subspace
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

private object PartitionedStartupRecord : RootDataModel<PartitionedStartupRecord>() {
    val value by string(1u)
}

private object OrdinaryStartupRecord : RootDataModel<OrdinaryStartupRecord>() {
    val value by string(1u)
}

class NativeStartupDirectoryCompatibilityTest {
    @Test
    fun reopeningRejectsAnExistingModelPartitionWithAReadOnlyDirectoryVersion() = runTest {
        val model = PartitionedStartupRecord
        val layer = DirectoryLayer(allowManualPrefixes = true)
        val id = Uuid.random().toString()
        val path = listOf("maryk", "test", "native-startup-directory", id)
        val partitionPrefix = "maryk-startup-partition-$id".encodeToByteArray()
        val partitionNodes = Subspace(partitionPrefix + byteArrayOf(0xfe.toByte()))
        val versionKey = partitionNodes.get(partitionNodes.getKey()).pack("version".encodeToByteArray())
        suspend fun open() = FoundationDBDataStore.open(
            directoryPath = path,
            dataModelsById = mapOf(1u to OrdinaryStartupRecord, 2u to model),
            directoryLayer = layer,
        )

        val db = openFoundationDatabase(null)
        try {
            db.run { transaction -> layer.createOrOpen(transaction, path).awaitResult() }
            db.run { transaction ->
                layer.create(transaction, path + model.Meta.name, DirectoryLayer.PARTITION_LAYER, partitionPrefix).awaitResult()
            }
            open().close()
            db.run { transaction ->
                val version = checkNotNull(transaction.get(versionKey).awaitResult())
                // The partition's directory-layer version encodes its minor version at byte four.
                assertEquals(0, version[4].toInt())
                version[4] = 1
                transaction.set(versionKey, version)
            }

            val error = assertFailsWith<DirectoryVersionException> { open().close() }
            assertContains(error.message.orEmpty(), "minor version is read-only")
        } finally {
            db.close()
        }
    }
}
