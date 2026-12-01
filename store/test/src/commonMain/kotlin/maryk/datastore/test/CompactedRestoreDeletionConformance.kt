package maryk.datastore.test

import maryk.core.exceptions.StorageException
import maryk.core.models.key
import maryk.core.query.requests.get
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.ReplicationTombstoneCompactor
import maryk.datastore.shared.backup
import maryk.datastore.shared.restore
import maryk.test.models.SimpleMarykModel
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val restoreModel = SimpleMarykModel
val compactedRestoreKey = restoreModel.key(ByteArray(restoreModel.Meta.keyByteSize) { 17 })

private fun addition(version: ULong, message: String) = UpdateResponse(restoreModel,
    AdditionUpdate(compactedRestoreKey, version, version, 0, false, restoreModel.create { value with message }))

suspend fun <T> seedCompactedRestoreDeletion(target: T) where T : IsDataStore, T : ReplicationTombstoneCompactor {
    target.processUpdate(addition(10uL, "haha to delete"))
    target.processUpdate(UpdateResponse(restoreModel, RemovalUpdate(compactedRestoreKey, 30uL, HardDelete)))
    target.compactReplicationTombstones(30uL)
}

suspend fun checkCompactedRestoreDeletion(source: IsDataStore, target: IsDataStore) {
    source.processUpdate(addition(20uL, "haha too old"))
    val older = AtomicRestoreBackup()
    source.backup(older, snapshotVersion = 21uL)
    assertFailsWith<StorageException> { target.restore(older, requireEmpty = false) }
    assertTrue(target.execute(restoreModel.get(compactedRestoreKey)).values.isEmpty())

    source.processUpdate(UpdateResponse(restoreModel, RemovalUpdate(compactedRestoreKey, 31uL, HardDelete)))
    source.processUpdate(addition(40uL, "haha new lifetime"))
    val newer = AtomicRestoreBackup()
    source.backup(newer, snapshotVersion = 41uL)
    target.restore(newer, requireEmpty = false)
    assertEquals(40uL, target.execute(restoreModel.get(compactedRestoreKey)).values.single().firstVersion)
}
