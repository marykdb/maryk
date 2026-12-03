package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.models.RootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.responses.TransactionStatus
import maryk.datastore.shared.beginTransaction
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import maryk.createTestDBFolder
import maryk.deleteFolder

private object ReadOptimizationModel : RootDataModel<ReadOptimizationModel>() {
    val label by string(index = 1u)
    val note by string(index = 2u, required = false)
    val entries by map(index = 3u, keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
}

class ReadOptimizationTest {
    @Test
    fun pointHistoryRetainsProjectionAndCutoffAcrossPages() = runTest {
        val folder = createTestDBFolder("projected-point-history")
        val model = ReadOptimizationModel
        try {
            RocksDBDataStore.open(
                relativePath = folder, dataModelsById = mapOf(1u to model), keepAllVersions = true, keepUpdateHistoryIndex = true,
            ).use {
                val added = assertIs<AddSuccess<ReadOptimizationModel>>(
                    execute(model.add(model.create {
                        label with "first"
                        note with "initial"
                        entries with emptyMap()
                    })).statuses.single()
                )
                suspend fun changeLabel(label: String) = assertIs<ChangeSuccess<ReadOptimizationModel>>(
                    execute(model.change(added.key.change(Change(model.label.ref() with label)))).statuses.single()
                )
                val second = changeLabel("second")
                val _ = execute(model.change(added.key.change(Change(model.note.ref() with "unselected"))))
                val third = changeLabel("third")
                val request = model.getUpdateHistory(added.key, select = model.graph { listOf(label) }, limit = 1u)
                val firstPage = execute(request)
                val newest = assertIs<ChangeUpdate<ReadOptimizationModel>>(firstPage.updates.single())
                assertEquals(third.version, newest.version)
                assertEquals(listOf(Change(model.label.ref() with "third")), newest.changes)

                val _ = execute(model.delete(added.key))
                val secondPage = execute(request.copy(cursor = assertNotNull(firstPage.nextCursor)))
                val previous = assertIs<ChangeUpdate<ReadOptimizationModel>>(secondPage.updates.single())
                assertEquals(second.version, previous.version)
                assertEquals(listOf(Change(model.label.ref() with "second")), previous.changes)
                val lastPage = execute(request.copy(cursor = assertNotNull(secondPage.nextCursor)))
                val creation = assertIs<AdditionUpdate<ReadOptimizationModel>>(lastPage.updates.single())
                assertEquals(added.version, creation.version)
                assertEquals(added.version, creation.firstVersion)
                assertEquals("first", creation.values[model.label.ref()])
                assertNull(creation.values[model.note.ref()])
                assertNull(lastPage.nextCursor)
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun distinctFullBatchMatchesSingleReadsAcrossDeletionAndMissingRows() = runTest {
        val folder = createTestDBFolder("distinct-full-reads")
        val model = ReadOptimizationModel
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
        try {
            val added = store.execute(model.add(*Array(3) { index ->
                model.create {
                    label with "record-$index"
                    entries with mapOf("entry" to "value-$index")
                }
            })).statuses.map { assertIs<AddSuccess<ReadOptimizationModel>>(it) }
            val last = added.last()
            assertIs<DeleteSuccess<ReadOptimizationModel>>(store.execute(model.delete(last.key)).statuses.single())
            val missing = Key<ReadOptimizationModel>(last.key.bytes.apply { this[0] = (this[0].toInt() xor 127).toByte() })
            val keys = listOf(last.key, added.first().key, missing, added[1].key)
            for (version in listOf(null, last.version)) {
                for (filterDeleted in listOf(false, true)) {
                    val expected = keys.flatMap { key ->
                        store.execute(model.get(key, toVersion = version, filterSoftDeleted = filterDeleted)).values
                    }
                    val batch = store.execute(model.get(*keys.toTypedArray(), toVersion = version, filterSoftDeleted = filterDeleted))
                    assertEquals(expected, batch.values)
                }
            }

            store.db.delete(store.getColumnFamilies(model).table, last.key.bytes)
            val repeated = arrayOf(last.key, added.first().key, last.key)
            assertEquals(
                store.execute(model.get(added.first().key)).values,
                store.execute(model.get(*repeated)).values,
            )
            assertFailsWith<StorageException> {
                store.execute(model.get(*repeated, filterSoftDeleted = false))
            }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun historicalGetsFindAnArchivedOnlyDeletionMarker() = runTest {
        val folder = createTestDBFolder("archived-only-delete-projection")
        val model = ReadOptimizationModel
        val store = RocksDBDataStore.open(relativePath = folder, dataModelsById = mapOf(1u to model))
        try {
            val (added, peer) = store.execute(model.add(
                model.create {
                    label with "before deletion"
                    entries with mapOf("a" to "retained")
                },
                model.create {
                    label with "still visible"
                    entries with mapOf("b" to "retained")
                },
            )).statuses.map { assertIs<AddSuccess<ReadOptimizationModel>>(it) }
            val deleted = assertIs<DeleteSuccess<ReadOptimizationModel>>(store.execute(model.delete(added.key)).statuses.single())
            val table = store.getColumnFamilies(model).table
            store.db.delete(table, added.key.bytes + SOFT_DELETE_INDICATOR)
            val select = model.graph { listOf(label) }
            val before = store.execute(model.get(added.key, select = select, toVersion = added.version)).values.single()
            assertEquals(added.version, before.lastVersion)
            assertEquals("before deletion", before.values[model.label.ref()])
            assertTrue(store.execute(model.get(added.key, select = select, toVersion = deleted.version)).values.isEmpty())
            val after = store.execute(model.get(
                added.key, select = select, toVersion = deleted.version, filterSoftDeleted = false,
            )).values.single()
            assertTrue(after.isDeleted)
            assertEquals(deleted.version, after.lastVersion)
            val keys = arrayOf(added.key, peer.key, added.key)
            for (cutoff in listOf(added.version, deleted.version)) {
                val expected = keys.flatMap { key -> store.execute(model.get(key, select = select, toVersion = cutoff)).values }
                assertEquals(expected, store.execute(model.get(*keys, select = select, toVersion = cutoff)).values)
            }
        } finally {
            store.close()
            deleteFolder(folder)
        }
    }

    @Test
    fun batchedReadsPreserveOrderDuplicatesMissingAndSelection() = runTest {
        val store = RocksDBDataStore.open(relativePath = createTestDBFolder("read-optimization"), dataModelsById = mapOf(1u to ReadOptimizationModel), keepAllVersions = true)
        try {
            val keys = store.execute(ReadOptimizationModel.add(*Array(265) { index ->
                ReadOptimizationModel.create { label with "record-$index"; entries with mapOf("child" to "$index") }
            })).statuses.map { assertIs<AddSuccess<ReadOptimizationModel>>(it).key }
            val missing = Key<ReadOptimizationModel>(keys.first().bytes.copyOf().apply { this[0] = (this[0].toInt() xor 127).toByte() })
            val requested = keys.reversed() + listOf(missing, keys.first(), keys.last())
            val result = store.execute(ReadOptimizationModel.get(*requested.toTypedArray(), select = ReadOptimizationModel.graph { listOf(label) }))
            assertEquals(keys.reversed() + listOf(keys.first(), keys.last()), result.values.map { it.key })
            result.values.forEach { assertNull(it.values[ReadOptimizationModel.entries.ref()]) }
        } finally { store.close() }
    }

    @Test
    fun batchedReadsSeeEarlierTransactionAdditions() = runTest {
        val store = RocksDBDataStore.open(relativePath = createTestDBFolder("read-optimization"), dataModelsById = mapOf(1u to ReadOptimizationModel), keepAllVersions = true)
        try {
            val objects = Array(10) { index -> ReadOptimizationModel.create {
                label with "staged-$index"; entries with mapOf("child" to "$index")
            } }
            val keys = objects.map { ReadOptimizationModel.key(it) }
            val transaction = store.beginTransaction()
            transaction.execute(ReadOptimizationModel.add(*keys.zip(objects.toList()).toTypedArray()))
            val read = transaction.execute(ReadOptimizationModel.get(*keys.reversed().toTypedArray(),
                select = ReadOptimizationModel.graph { listOf(label) })).response
            assertEquals(keys.reversed(), read.values.map { it.key })
            assertEquals(TransactionStatus.Committed, transaction.commit().status)
        } finally { store.close() }
    }

    @Test
    fun historicalReadsKeepVisibleDeletionsAndCollectionChildren() = runTest {
        val store = RocksDBDataStore.open(relativePath = createTestDBFolder("read-optimization"), dataModelsById = mapOf(1u to ReadOptimizationModel), keepAllVersions = true)
        try {
            val add = assertIs<AddSuccess<ReadOptimizationModel>>(store.execute(ReadOptimizationModel.add(
                ReadOptimizationModel.create { label with "first"; note with "visible"; entries with mapOf("a" to "old", "b" to "retained") }
            )).statuses.single())
            val selectedNote = store.execute(ReadOptimizationModel.get(add.key,
                select = ReadOptimizationModel.graph { listOf(note) })).values.single()
            assertEquals("visible", selectedNote.values[ReadOptimizationModel.note.ref()])
            assertNull(selectedNote.values[ReadOptimizationModel.label.ref()])
            assertNull(selectedNote.values[ReadOptimizationModel.entries.ref()])
            val changed = assertIs<ChangeSuccess<ReadOptimizationModel>>(store.execute(ReadOptimizationModel.change(add.key.change(Change(
                ReadOptimizationModel.ref { label } with "second",
                ReadOptimizationModel.ref { note } with null,
                ReadOptimizationModel.ref { entries } with mapOf("b" to "retained", "c" to "new"),
            )))).statuses.single())
            repeat(20) { index -> store.execute(ReadOptimizationModel.change(add.key.change(Change(ReadOptimizationModel.ref { label } with "later-$index")))) }
            val old = store.execute(ReadOptimizationModel.get(add.key, toVersion = add.version)).values.single()
            assertEquals("first", old.values[ReadOptimizationModel.label.ref()])
            assertEquals(mapOf("a" to "old", "b" to "retained"), old.values[ReadOptimizationModel.entries.ref()])
            assertEquals(add.version, old.firstVersion)
            assertEquals(add.version, old.lastVersion)
            assertTrue(store.execute(ReadOptimizationModel.get(add.key, toVersion = add.version - 1uL)).values.isEmpty())
            val missing = ReadOptimizationModel.key(ByteArray(add.key.size))
            assertTrue(store.execute(ReadOptimizationModel.get(missing, toVersion = add.version)).values.isEmpty())
            val atChange = store.execute(ReadOptimizationModel.get(add.key, toVersion = changed.version)).values.single()
            assertEquals("second", atChange.values[ReadOptimizationModel.label.ref()])
            assertNull(atChange.values[ReadOptimizationModel.note.ref()])
            assertEquals(mapOf("b" to "retained", "c" to "new"), atChange.values[ReadOptimizationModel.entries.ref()])
            val projected = store.execute(ReadOptimizationModel.get(add.key, toVersion = changed.version,
                select = ReadOptimizationModel.graph { listOf(label, note) })).values.single()
            assertEquals("second", projected.values[ReadOptimizationModel.label.ref()])
            assertNull(projected.values[ReadOptimizationModel.note.ref()])
            assertNull(projected.values[ReadOptimizationModel.entries.ref()])
            assertEquals(add.version, projected.firstVersion)
            assertEquals(changed.version, projected.lastVersion)
            val deleted = assertIs<DeleteSuccess<ReadOptimizationModel>>(
                store.execute(ReadOptimizationModel.delete(add.key)).statuses.single()
            )
            assertEquals(atChange, store.execute(ReadOptimizationModel.get(add.key, toVersion = changed.version)).values.single())
            assertTrue(store.execute(ReadOptimizationModel.get(add.key, toVersion = deleted.version)).values.isEmpty())
            val retained = store.execute(ReadOptimizationModel.get(
                add.key, toVersion = deleted.version, filterSoftDeleted = false,
            )).values.single()
            assertTrue(retained.isDeleted)
            assertEquals(add.version, retained.firstVersion)
            assertEquals(deleted.version, retained.lastVersion)
            assertEquals(mapOf("b" to "retained", "c" to "new"), retained.values[ReadOptimizationModel.entries.ref()])
        } finally { store.close() }
    }
}
