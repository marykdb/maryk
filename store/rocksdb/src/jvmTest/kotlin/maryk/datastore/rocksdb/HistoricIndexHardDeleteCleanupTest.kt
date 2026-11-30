package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.query.changes.Change
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.change
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.createTestDBFolder
import maryk.datastore.test.HistoricFallbackCleanupRecord
import maryk.datastore.test.assertHardDeleteCleansInitiallyAbsentFallback
import maryk.deleteFolder
import maryk.test.models.Option
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

private fun RocksDBDataStore.historicIndexRows(): List<Pair<Bytes, Bytes>> {
    val families = getColumnFamilies(1u) as HistoricTableColumnFamilies
    return db.newIterator(families.historic.index).use { iterator ->
        iterator.seekToFirst()
        buildList {
            while (iterator.isValid()) {
                add(Bytes(iterator.key()) to Bytes(iterator.value()))
                iterator.next()
            }
        }
    }
}

class HistoricIndexHardDeleteCleanupTest {
    @Test
    fun hardDeleteRemovesHistoricalFallbackForAnInitiallyAbsentValue() = runTest {
        val folder = createTestDBFolder("historic-index-optional-fallback-cleanup")
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to HistoricFallbackCleanupRecord))
        try {
            val store = open()
            val expected = try {
                assertHardDeleteCleansInitiallyAbsentFallback(store, store::historicIndexRows)
            } finally {
                store.close()
            }
            val reopened = open()
            try {
                assertEquals(expected, reopened.historicIndexRows())
            } finally {
                reopened.close()
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun hardDeleteRemovesFormerIndexRowsAndTheirReleaseMarkers() = runTest {
        val folder = createTestDBFolder("historic-index-owned-revisions")
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to TestMarykModel))
        fun record(sequence: UInt) = TestMarykModel.create {
            int with 5
            uint with sequence
            double with 1.2
            dateTime with LocalDateTime(2024, 1, 1, 0, 0)
            bool with true
            enum with Option.V1
        }
        val store = open()
        var reopened: RocksDBDataStore? = null
        try {
            assertIs<AddSuccess<TestMarykModel>>(store.execute(TestMarykModel.add(record(1u))).statuses.single())
            val survivingRows = store.historicIndexRows()
            val added = assertIs<AddSuccess<TestMarykModel>>(store.execute(TestMarykModel.add(record(2u))).statuses.single())
            assertIs<ChangeSuccess<TestMarykModel>>(store.execute(TestMarykModel.change(added.key.change(
                Change(TestMarykModel.int.ref() with 6),
            ))).statuses.single())
            assertNotEquals(survivingRows, store.historicIndexRows())
            assertIs<DeleteSuccess<TestMarykModel>>(store.execute(TestMarykModel.delete(added.key, hardDelete = true)).statuses.single())
            assertEquals(survivingRows, store.historicIndexRows())
            store.close()
            reopened = open()
            assertEquals(survivingRows, reopened.historicIndexRows())
        } finally {
            reopened?.close()
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun hardDeleteRemovesHistoricIndexLookupsBeforeDeletion() = runTest {
        val folder = createTestDBFolder("historic-index-hard-delete-cleanup")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to TestMarykModel),
            )

            val original = TestMarykModel.create {
                int with 5
                uint with 1u
                double with 1.2
                dateTime with LocalDateTime(2024, 1, 1, 0, 0)
                bool with true
                enum with Option.V1
            }

            val addStatus = assertIs<AddSuccess<TestMarykModel>>(
                store.execute(TestMarykModel.add(original)).statuses.single()
            )

            val changeStatus = assertIs<ChangeSuccess<TestMarykModel>>(
                store.execute(
                    TestMarykModel.change(
                        addStatus.key.change(
                            Change(TestMarykModel.int.ref() with 6)
                        )
                    )
                ).statuses.single()
            )

            val deleteStatus = assertIs<DeleteSuccess<TestMarykModel>>(
                store.execute(
                    TestMarykModel.delete(addStatus.key, hardDelete = true)
                ).statuses.single()
            )

            assertEquals(0, store.execute(
                TestMarykModel.scan(
                    where = Equals(TestMarykModel.int.ref() with 5),
                    toVersion = addStatus.version
                )
            ).values.size)

            assertEquals(0, store.execute(
                TestMarykModel.scan(
                    where = Equals(TestMarykModel.int.ref() with 6),
                    toVersion = changeStatus.version
                )
            ).values.size)

            assertEquals(0, store.execute(
                TestMarykModel.scan(
                    where = Equals(TestMarykModel.int.ref() with 6),
                    toVersion = deleteStatus.version
                )
            ).values.size)

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }
}
