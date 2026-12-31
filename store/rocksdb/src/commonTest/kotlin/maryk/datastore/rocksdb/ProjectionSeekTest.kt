package maryk.datastore.rocksdb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.createTestDBFolder
import maryk.datastore.rocksdb.processors.LAST_VERSION_INDICATOR
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.datastore.rocksdb.processors.helpers.projectedQualifierRetriever
import maryk.datastore.rocksdb.processors.processScanRequest
import maryk.datastore.rocksdb.processors.readTransactionIntoValuesWithMetaData
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.encryption.AesGcmHmacSha256EncryptionProvider
import maryk.deleteFolder
import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.ReadOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object CollectionProjectionModel : RootDataModel<CollectionProjectionModel>() {
    val entries by map(1u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
    val title by string(2u)
    val optional by string(3u, required = false)
}

private object EncryptedProjectionModel : RootDataModel<EncryptedProjectionModel>() {
    val entries by map(1u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
    val title by string(2u)
    val secret by string(3u, sensitive = true, required = false)
}

class ProjectionSeekTest {
    @Test
    fun scanClosesItsIteratorsBeforePublishingThePage() = runTest {
        val folder = createTestDBFolder("projection-close-before-response")
        val model = CollectionProjectionModel
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
        try {
            assertIs<AddSuccess<CollectionProjectionModel>>(store.execute(model.add(
                model.create { entries with mapOf("a" to "b"); title with "value" },
            )).statuses.single())
            var opened = 0
            var closed = 0
            var outstandingAtCompletion: Int? = null
            val accessor = object : DBAccessor(store) {
                override fun getIterator(readOptions: ReadOptions, columnFamilyHandle: ColumnFamilyHandle): DBIterator {
                    opened++
                    return object : DBIterator(store.db.newIterator(columnFamilyHandle, readOptions)) {
                        override fun close() {
                            super.close()
                            closed++
                        }
                    }
                }
            }
            val action = StoreAction(model.scan(allowTableScan = true), CompletableDeferred())
            action.response.invokeOnCompletion { outstandingAtCompletion = opened - closed }
            accessor.use {
                RocksDBReadContext.create(store.db, it).use { context ->
                    store.processScanRequest(action, context)
                }
            }
            assertEquals("value", action.response.await().values.single().values { title })
            assertTrue(opened > 0)
            assertEquals(0, outstandingAtCompletion)
            assertEquals(opened, closed)
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun projectedSeeksPreserveExactKeysAcrossGapsAndDifferentQualifierLengths() = runTest {
        val folder = createTestDBFolder("projection-key-reuse")
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to CollectionProjectionModel))
        try {
            val table = store.getColumnFamilies(CollectionProjectionModel).table
            val key = ByteArray(16) { (it * 31).toByte() }
            val nextKey = ByteArray(16) { -1 }
            val selected = listOf(
                byteArrayOf(2), byteArrayOf(4), byteArrayOf(6), byteArrayOf(6),
                byteArrayOf(8, 1), byteArrayOf(8, 2), byteArrayOf(8, 3),
                byteArrayOf(127), byteArrayOf(-128), byteArrayOf(-1),
            )
            val present = listOf(selected[0], selected[1], selected[2], selected[4], selected[6], selected[8])
            store.db.put(table, key, key)
            for (suffix in present) store.db.put(table, key + suffix, suffix)
            for (i in 1..7 step 2) store.db.put(table, key + i.toByte(), key)
            store.db.put(table, key + byteArrayOf(8, 2, 1), key)
            store.db.put(table, nextKey, key)
            store.db.put(table, nextKey + selected.last(), key)

            DBIterator(store.db.newIterator(table, store.sequentialReadOptions)).use { iterator ->
                iterator.seek(key)
                val keys = mutableListOf<ByteArray>()
                val readers = mutableListOf<() -> ByteArray>()
                val read = requireNotNull(projectedQualifierRetriever(iterator, key, selected) { keys += it })
                while (read { reader, size -> readers += { ByteArray(size, reader) } }) {
                    assertContentEquals(present[readers.lastIndex], iterator.value())
                }
                assertEquals(present.size, readers.size)
                for (i in present.indices) {
                    assertContentEquals(key + present[i], keys[i])
                    assertContentEquals(present[i], readers[i]())
                }

                // At the end of the table a duplicate must not cause a seek back to the last cell.
                iterator.seek(nextKey)
                val repeated = listOf(selected.last(), selected.last().copyOf())
                val last = requireNotNull(projectedQualifierRetriever(iterator, nextKey, repeated) {})
                assertTrue(last { reader, size -> assertContentEquals(selected.last(), ByteArray(size, reader)) })
                repeat(2) { assertTrue(!last { _, _ -> error("Read the same cell twice") }) }
            }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun incompleteSoftDeleteMarkerCannotExposeADeletedRecord() = runTest {
        val folder = createTestDBFolder("projection-incomplete-soft-delete")
        val model = CollectionProjectionModel
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
        try {
            val added = assertIs<AddSuccess<CollectionProjectionModel>>(store.execute(model.add(
                model.create { entries with emptyMap<String, String>(); title with "deleted" },
            )).statuses.single())
            val deleted = assertIs<DeleteSuccess<CollectionProjectionModel>>(store.execute(model.delete(added.key)).statuses.single())
            val visible = model.get(added.key, select = model.graph { listOf(title) })
            assertTrue(store.execute(visible).values.isEmpty())

            val families = store.getColumnFamilies(model)
            store.db.put(families.table, added.key.bytes + SOFT_DELETE_INDICATOR, deleted.version.toByteArray())
            assertFailsWith<StorageException> { store.execute(visible) }
            assertFailsWith<StorageException> { store.execute(model.get(added.key, filterSoftDeleted = false)) }
            assertFailsWith<StorageException> { store.execute(model.getChanges(added.key, filterSoftDeleted = false)) }
            assertFailsWith<StorageException> { store.execute(model.scan(allowTableScan = true)) }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun selectedCellsCannotCarryARevisionNewerThanTheCurrentRecord() = runTest {
        val folder = createTestDBFolder("projection-revision-contradiction")
        val model = CollectionProjectionModel
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
        try {
            val added = assertIs<AddSuccess<CollectionProjectionModel>>(store.execute(model.add(
                model.create { entries with mapOf("unselected" to "value"); title with "before" },
            )).statuses.single())
            val titleChange = Change(model.title.ref() with "after")
            val changed = assertIs<ChangeSuccess<CollectionProjectionModel>>(store.execute(
                model.change(added.key.change(titleChange)),
            ).statuses.single())
            val selectTitle = model.graph { listOf(title) }
            val current = model.get(added.key, select = selectTitle)
            assertEquals(changed.version, store.execute(current).values.single().lastVersion)
            assertEquals(changed.version, store.execute(model.get(added.key, select = model.graph { emptyList() })).values.single().lastVersion)

            val families = store.getColumnFamilies(model)
            store.db.put(families.table, added.key.bytes + LAST_VERSION_INDICATOR, added.version.toByteArray())
            assertFailsWith<StorageException> { store.execute(current) }
            assertFailsWith<StorageException> { store.execute(model.get(added.key)) }
            assertFailsWith<StorageException> { store.execute(model.scan(select = selectTitle, allowTableScan = true)) }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun scanProjectionUsesEachRecordsKeyAndDeletionMetadata() = runTest {
        val store = RocksDBDataStore.open(relativePath = createTestDBFolder("projection-scan"), dataModelsById = mapOf(1u to CollectionProjectionModel))
        try {
            val added = store.execute(CollectionProjectionModel.add(
                CollectionProjectionModel.create { entries with (0 until 64).associate { "$it" to "hidden" }; title with "first"; optional with "present" },
                CollectionProjectionModel.create { entries with mapOf("other" to "hidden"); title with "second" },
            )).statuses.map { assertIs<AddSuccess<CollectionProjectionModel>>(it) }
            val selected = CollectionProjectionModel.graph { listOf(title, optional) }
            val rows = store.execute(CollectionProjectionModel.scan(select = selected, allowTableScan = true)).values.associateBy { it.key }
            assertEquals("first", rows.getValue(added[0].key).values { title })
            assertEquals("present", rows.getValue(added[0].key).values { optional })
            assertEquals("second", rows.getValue(added[1].key).values { title })
            assertNull(rows.getValue(added[1].key).values { optional })
            rows.values.forEach { assertNull(it.values { entries }) }
            store.execute(CollectionProjectionModel.delete(added[0].key))
            val visible = store.execute(CollectionProjectionModel.scan(select = selected, allowTableScan = true)).values
            assertEquals(listOf(added[1].key), visible.map { it.key })
            val deleted = store.execute(CollectionProjectionModel.scan(select = selected, filterSoftDeleted = false, allowTableScan = true)).values.associateBy { it.key }
            assertTrue(deleted.getValue(added[0].key).isDeleted)
            assertEquals(false, deleted.getValue(added[1].key).isDeleted)
            assertTrue(deleted.getValue(added[0].key).lastVersion > added[0].version)
        } finally { store.close() }
    }

    @Test
    fun scalarProjectionPreservesEncryptedValuesAndMissingProperties() = runTest {
        val store = RocksDBDataStore.open(
            relativePath = createTestDBFolder("projection-encrypted"),
            dataModelsById = mapOf(1u to EncryptedProjectionModel),
            fieldEncryptionProvider = AesGcmHmacSha256EncryptionProvider(
                ByteArray(32) { it.toByte() }, ByteArray(32) { (it + 32).toByte() },
            ),
        )
        try {
            val added = store.execute(EncryptedProjectionModel.add(
                EncryptedProjectionModel.create { entries with mapOf("child" to "hidden"); title with "first"; secret with "Zoë's private note" },
                EncryptedProjectionModel.create { entries with mapOf("child" to "hidden"); title with "second" },
            )).statuses.map { assertIs<AddSuccess<EncryptedProjectionModel>>(it) }
            val selected = EncryptedProjectionModel.graph { listOf(title, secret) }
            val rows = store.execute(EncryptedProjectionModel.get(added[1].key, added[0].key, select = selected)).values
            assertEquals("second", rows[0].values { title })
            assertNull(rows[0].values { secret })
            assertEquals("Zoë's private note", rows[1].values { secret })
            assertNull(rows[1].values { entries })
            assertEquals(added[0].version, rows[1].lastVersion)
        } finally { store.close() }
    }

    @Test
    fun largeScalarProjectionPreservesValuesAndRequestOrder() = runTest {
        val store = RocksDBDataStore.open(relativePath = createTestDBFolder("projection-large"), dataModelsById = mapOf(1u to CollectionProjectionModel))
        try {
            val large = "x".repeat(280_000)
            val added = store.execute(CollectionProjectionModel.add(
                CollectionProjectionModel.create { entries with mapOf("child" to "hidden"); title with large },
                CollectionProjectionModel.create { entries with mapOf("child" to "hidden"); title with "small" },
            )).statuses.map { assertIs<AddSuccess<CollectionProjectionModel>>(it) }
            val rows = store.execute(CollectionProjectionModel.get(added[1].key, added[0].key, added[1].key,
                select = CollectionProjectionModel.graph { listOf(title, optional) })).values
            assertEquals(listOf("small", large, "small"), rows.map { it.values { title } })
            rows.forEach { assertNull(it.values { optional }); assertNull(it.values { entries }) }
        } finally { store.close() }
    }

    @Test
    fun scalarProjectionSkipsCollectionCellsAndPreservesMetadata() = runTest {
        val store = RocksDBDataStore.open(
            relativePath = createTestDBFolder("projection-seek"),
            dataModelsById = mapOf(1u to CollectionProjectionModel),
        )
        try {
            val added = assertIs<AddSuccess<CollectionProjectionModel>>(store.execute(CollectionProjectionModel.add(
                CollectionProjectionModel.create {
                    entries with (0 until 2048).associate { "item-$it" to "value-$it" }
                    title with "metadata after collection"
                },
            )).statuses.single())
            var advances = 0
            val families = store.getColumnFamilies(CollectionProjectionModel)
            val selected = CollectionProjectionModel.graph { listOf(title, optional) }
            object : DBIterator(store.db.newIterator(families.table, store.sequentialReadOptions)) {
                override fun next() { advances++; super.next() }
            }.use { iterator ->
                val result = requireNotNull(CollectionProjectionModel.readTransactionIntoValuesWithMetaData(
                    iterator, store, added.version, families, added.key, selected, null,
                ) { _, _, reader -> reader() })
                assertEquals("metadata after collection", result.values { title })
                assertNull(result.values { optional })
                assertNull(result.values { entries })
                assertEquals(added.version, result.firstVersion)
                assertEquals(added.version, result.lastVersion)
                assertTrue(advances < 10, "Projection walked $advances cells of an unselected collection")
            }
            store.execute(CollectionProjectionModel.delete(added.key))
            val result = store.execute(CollectionProjectionModel.get(
                added.key, select = selected, filterSoftDeleted = false,
            )).values.single()
            assertTrue(result.isDeleted)
            assertTrue(result.lastVersion > added.version)
            assertEquals("metadata after collection", result.values { title })
            val historic = store.execute(CollectionProjectionModel.get(
                added.key, select = selected, toVersion = added.version,
            )).values.single()
            assertEquals("metadata after collection", historic.values { title })
            assertEquals(false, historic.isDeleted)
        } finally {
            store.close()
        }
    }
}
