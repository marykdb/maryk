
package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.models.graph
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.foundationdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.test.models.Log
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class MalformedSoftDeleteCurrentRowFoundationDBTest {
    @Test
    fun overlongPropertyQualifierFailsCurrentGet() = runTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "overlong-property-qualifier", Uuid.random().toString()),
            keepAllVersions = true,
            dataModelsById = mapOf(1u to Log),
        )
        try {
            val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("stored"))).statuses.single())
            val prefix = store.getTableDirs(Log).tablePrefix
            store.runTransaction { tr ->
                tr.set(
                    packKey(prefix, added.key.bytes + byteArrayOf(0x89.toByte(), 0)),
                    HLC.toStorageBytes(HLC(added.version)) + byteArrayOf(1) + "alias".encodeToByteArray(),
                )
            }
            assertFails { store.execute(Log.get(added.key)) }
        } finally {
            store.close()
        }
    }

    @Test
    fun rejectsMalformedCurrentSoftDeleteRowUntilAnExplicitDeleteRepairsIt() = runTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "malformed-soft-delete-current-row", Uuid.random().toString()),
            keepAllVersions = true,
            dataModelsById = mapOf(1u to Log),
        )

        try {
            val values = Log("live-log")
            val addStatus = assertIs<AddSuccess<Log>>(store.execute(Log.add(values)).statuses.single())
            val key = addStatus.key

            val tableDirs = store.getTableDirs(Log)
            val selectMessage = Log.graph { listOf(message) }
            for (payload in listOf(byteArrayOf(), byteArrayOf(1, 0))) {
                store.runTransaction { tr ->
                    tr.set(
                        packKey(tableDirs.tablePrefix, key.bytes + SOFT_DELETE_INDICATOR),
                        HLC.toStorageBytes(HLC(addStatus.version + 1u)) + payload,
                    )
                }
                for (filterSoftDeleted in listOf(false, true)) {
                    assertFailsWith<StorageException> {
                        store.execute(Log.get(key, filterSoftDeleted = filterSoftDeleted))
                    }
                    assertFailsWith<StorageException> {
                        store.execute(Log.get(key, select = selectMessage, filterSoftDeleted = filterSoftDeleted))
                    }
                    assertFailsWith<StorageException> {
                        store.execute(Log.scan(filterSoftDeleted = filterSoftDeleted, allowTableScan = true))
                    }
                    assertFailsWith<StorageException> {
                        store.execute(Log.getChanges(key, maxVersions = 1u, filterSoftDeleted = filterSoftDeleted))
                    }
                }
            }

            val changeStatus = assertIs<ChangeSuccess<Log>>(
                store.execute(
                    Log.change(
                        key.change(ObjectSoftDeleteChange(true))
                    )
                ).statuses.single()
            )

            val deletedResponse = store.execute(
                Log.get(
                    key,
                    filterSoftDeleted = false,
                )
            )
            assertEquals(1, deletedResponse.values.size)
            assertTrue(changeStatus.version > addStatus.version)
            assertTrue(deletedResponse.values.single().isDeleted)
        } finally {
            store.close()
        }
    }

    @Test
    fun currentPointAndScanRejectASelectedCellNewerThanTheRowVersion() = runTest {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "contradictory-current-revision", Uuid.random().toString()),
            dataModelsById = mapOf(1u to Log),
        )
        try {
            val added = assertIs<AddSuccess<Log>>(store.execute(Log.add(Log("before"))).statuses.single())
            val changed = assertIs<ChangeSuccess<Log>>(store.execute(
                Log.change(added.key.change(Change(Log.message.ref() with "after"))),
            ).statuses.single())
            val selected = Log.graph { listOf(message) }
            val point = Log.get(added.key, select = selected)
            assertEquals(changed.version, store.execute(point).values.single().lastVersion)
            val prefix = store.getTableDirs(Log).tablePrefix
            store.runTransaction { tr ->
                tr.set(packKey(prefix, added.key.bytes), HLC.toStorageBytes(HLC(added.version)))
            }
            assertFailsWith<StorageException> { store.execute(point) }
            assertFailsWith<StorageException> { store.execute(Log.get(added.key)) }
            assertFailsWith<StorageException> { store.execute(Log.scan(select = selected, allowTableScan = true)) }
        } finally {
            store.close()
        }
    }
}
