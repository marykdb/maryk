package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.string
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanChanges
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.foundationdb.processors.SOFT_DELETE_INDICATOR
import maryk.core.clock.HLC
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.packVersionedKey
import kotlin.uuid.Uuid
import kotlin.test.Test
import maryk.datastore.test.assertStatusIs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LegacySoftDeleteStateTest {
    @Test
    fun newestHistoricalStateWinsAndConflictingCopiesFail() = runTest {
        withDeletedRecord { store, added, deleted ->
            val restored = assertStatusIs<ChangeSuccess<LegacyStateModel>>(store.execute(
                LegacyStateModel.change(added.key.change(ObjectSoftDeleteChange(false))),
            ).statuses.single()).version
            val columns = store.getTableDirs(LegacyStateModel)
            val marker = packKey(columns.tablePrefix, added.key.bytes + SOFT_DELETE_INDICATOR)
            suspend fun markDeleted(version: ULong) {
                store.runTransaction { it.set(marker, HLC.toStorageBytes(HLC(version)) + byteArrayOf(1)) }
            }
            markDeleted(deleted)

            assertEquals(emptyList(), store.execute(LegacyStateModel.get(added.key, toVersion = deleted)).values)
            val point = LegacyStateModel.get(added.key, toVersion = restored)
            val row = store.execute(point).values.single()
            assertEquals("state", row.values { value })
            assertEquals(restored, row.lastVersion)
            assertEquals(listOf(row), store.execute(LegacyStateModel.scan(toVersion = restored, allowTableScan = true)).values)
            val identity = store.execute(
                LegacyStateModel.get(added.key, select = LegacyStateModel.graph { emptyList() }, toVersion = restored),
            ).values.single()
            assertEquals(restored, identity.lastVersion)

            markDeleted(restored)
            assertFailsWith<StorageException> { store.execute(point) }
            assertFailsWith<StorageException> {
                store.execute(LegacyStateModel.getChanges(added.key, fromVersion = restored, toVersion = restored, filterSoftDeleted = false))
            }
            assertFailsWith<StorageException> {
                store.execute(LegacyStateModel.scanChanges(fromVersion = restored, toVersion = restored, filterSoftDeleted = false))
            }
        }
    }

    @Test
    fun anOlderLifetimeMarkerDoesNotHideARecreatedKey() = runTest {
        withDeletedRecord { store, added, deleted ->
            assertStatusIs<DeleteSuccess<LegacyStateModel>>(store.execute(LegacyStateModel.delete(added.key, hardDelete = true)).statuses.single())
            val recreated = assertStatusIs<AddSuccess<LegacyStateModel>>(store.execute(
                LegacyStateModel.add(added.key to LegacyStateModel.create { value with "recreated" }),
            ).statuses.single())
            val columns = store.getTableDirs(LegacyStateModel)
            val marker = packKey(columns.tablePrefix, added.key.bytes + SOFT_DELETE_INDICATOR)
            store.runTransaction { it.set(marker, HLC.toStorageBytes(HLC(deleted)) + byteArrayOf(1)) }

            val point = store.execute(LegacyStateModel.get(added.key, toVersion = recreated.version)).values.single()
            assertEquals("recreated", point.values { value })
            assertEquals(recreated.version, point.firstVersion)
            assertEquals(recreated.version, point.lastVersion)
            assertEquals(false, point.isDeleted)
            assertEquals(listOf(point), store.execute(LegacyStateModel.scan(toVersion = recreated.version, allowTableScan = true)).values)
            assertEquals(added.key, store.execute(
                LegacyStateModel.get(added.key, select = LegacyStateModel.graph { emptyList() }, toVersion = recreated.version),
            ).values.single().key)
        }
    }

    @Test
    fun damagedFutureDeletionDoesNotBreakAnEarlierSnapshot() = runTest {
        withDeletedRecord { store, added, deleted ->
            val columns = store.getTableDirs(LegacyStateModel)
            val marker = packKey(columns.tablePrefix, added.key.bytes + SOFT_DELETE_INDICATOR)
            store.runTransaction { it.set(marker, HLC.toStorageBytes(HLC(deleted))) }

            val earlier = store.execute(LegacyStateModel.get(added.key, toVersion = added.version)).values.single()
            assertEquals("state", earlier.values { value })
            assertEquals(added.version, earlier.lastVersion)
            assertEquals(listOf(earlier), store.execute(LegacyStateModel.scan(toVersion = added.version, allowTableScan = true)).values)
            assertFailsWith<StorageException> {
                store.execute(LegacyStateModel.get(added.key, toVersion = deleted, filterSoftDeleted = false))
            }
        }
    }

    @Test
    fun damagedHistoricalDeletionCannotBeInterpretedAsARecordState() = runTest {
        withDeletedRecord { store, added, deleted ->
            assertStatusIs<ChangeSuccess<LegacyStateModel>>(store.execute(
                LegacyStateModel.change(added.key.change(ObjectSoftDeleteChange(false))),
            ).statuses.single())
            val columns = store.getTableDirs(LegacyStateModel) as HistoricTableDirectories
            val marker = packVersionedKey(columns.historicTablePrefix, added.key.bytes,
                encodeZeroFreeUsing01(byteArrayOf(SOFT_DELETE_INDICATOR)), version = HLC.toStorageBytes(HLC(deleted)))
            for (invalid in listOf(byteArrayOf(), byteArrayOf(0, 0))) {
                store.runTransaction { it.set(marker, invalid) }
                assertFailsWith<StorageException> {
                    store.execute(LegacyStateModel.get(added.key, toVersion = deleted))
                }
                assertFailsWith<StorageException> {
                    store.execute(LegacyStateModel.scan(toVersion = deleted, filterSoftDeleted = false, allowTableScan = true))
                }
                assertFailsWith<StorageException> {
                    store.execute(LegacyStateModel.getChanges(added.key, fromVersion = deleted, toVersion = deleted, filterSoftDeleted = false))
                }
            }
        }
    }

    private suspend fun withDeletedRecord(
        test: suspend (FoundationDBDataStore, AddSuccess<LegacyStateModel>, ULong) -> Unit,
    ) {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "historical-soft-delete-shape", Uuid.random().toString()),
            keepAllVersions = true, dataModelsById = mapOf(1u to LegacyStateModel),
        )
        try {
            val added = assertStatusIs<AddSuccess<LegacyStateModel>>(store.execute(
                LegacyStateModel.add(LegacyStateModel.create { value with "state" }),
            ).statuses.single())
            val deleted = assertStatusIs<DeleteSuccess<LegacyStateModel>>(store.execute(
                LegacyStateModel.delete(added.key, hardDelete = false),
            ).statuses.single()).version
            test(store, added, deleted)
        } finally {
            store.close()
        }
    }

    @Test
    fun missingDeletionRowKeepsSnapshotStateAndFiltersCorrect() = runTest {
        checkLegacyState(restored = false)
    }

    @Test
    fun missingRestorationRowOverridesOlderDeletionOnlyWithinItsWindow() = runTest {
        checkLegacyState(restored = true)
    }

    private suspend fun checkLegacyState(restored: Boolean) {
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "LegacySoftDeleteStateTest", Uuid.random().toString()), keepAllVersions = true, keepUpdateHistoryIndex = true,
            dataModelsById = mapOf(1u to LegacyStateModel),
        )
        try {
            val added = assertStatusIs<AddSuccess<LegacyStateModel>>(
                store.execute(LegacyStateModel.add(LegacyStateModel.create { value with "state" })).statuses.single()
            )
            val deleted = assertStatusIs<DeleteSuccess<LegacyStateModel>>(
                store.execute(LegacyStateModel.delete(added.key, hardDelete = false)).statuses.single()
            ).version
            val markerVersion = if (restored) assertStatusIs<ChangeSuccess<LegacyStateModel>>(
                store.execute(LegacyStateModel.change(added.key.change(ObjectSoftDeleteChange(false)))).statuses.single()
            ).version else deleted
            val columns = store.getTableDirs(LegacyStateModel) as HistoricTableDirectories
            store.runTransaction { tr ->
                tr.clear(packVersionedKey(columns.historicTablePrefix, added.key.bytes,
                    encodeZeroFreeUsing01(byteArrayOf(SOFT_DELETE_INDICATOR)), version = HLC.toStorageBytes(HLC(markerVersion))))
            }
            for ((version, expectedDeleted) in listOf(added.version to false, deleted to true) +
                if (restored) listOf(markerVersion to false) else emptyList()) {
                for (select in listOf(null, LegacyStateModel.graph { emptyList() })) {
                    val get = store.execute(LegacyStateModel.get(added.key, select = select, toVersion = version, filterSoftDeleted = false))
                    val scan = store.execute(LegacyStateModel.scan(select = select, toVersion = version, filterSoftDeleted = false, allowTableScan = true))
                    assertEquals(expectedDeleted, get.values.single().isDeleted, "Get at $version, restored=$restored, select=$select")
                    assertEquals(expectedDeleted, scan.values.single().isDeleted, "Scan at $version, restored=$restored, select=$select")
                    assertEquals(version, get.values.single().lastVersion)
                    assertEquals(version, scan.values.single().lastVersion)
                    val active = store.execute(LegacyStateModel.get(added.key, select = select, toVersion = version))
                    assertEquals(if (expectedDeleted) 0 else 1, active.values.size)
                    val activeScan = store.execute(LegacyStateModel.scan(select = select, toVersion = version, allowTableScan = true))
                    assertEquals(if (expectedDeleted) 0 else 1, activeScan.values.size)
                }
            }
            if (restored) {
                val empty = LegacyStateModel.graph { emptyList() }
                for (response in listOf(
                    store.execute(LegacyStateModel.getChanges(added.key, fromVersion = deleted, toVersion = markerVersion, select = empty)),
                    store.execute(LegacyStateModel.scanChanges(fromVersion = deleted, toVersion = markerVersion, select = empty))
                )) {
                    assertEquals(listOf(markerVersion), response.changes.flatMap { it.changes }.map { it.version })
                    assertEquals(listOf(ObjectSoftDeleteChange(false)), response.changes.single().changes.single().changes)
                }
                val history = store.execute(LegacyStateModel.getUpdateHistory(added.key, fromVersion = markerVersion, toVersion = markerVersion))
                assertEquals(listOf(markerVersion), history.updates.map { it.version })
            }
        } finally {
            store.close()
        }
    }
}

private object LegacyStateModel : RootDataModel<LegacyStateModel>(minimumKeyScanByteRange = 0u) {
    val value by string(1u)
}
