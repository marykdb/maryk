package maryk.engine

import maryk.core.models.ObjectDataModel
import maryk.mappedLayout
import maryk.string as dtoString
import kotlinx.serialization.Serializable
import maryk.contract.dataset
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.database.Commit
import maryk.database.Cursor
import maryk.database.Key
import maryk.database.RequestId
import maryk.database.Revision
import maryk.database.Write
import maryk.datastore.memory.InMemoryDataStore
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.refs.View
import maryk.sync.Outcome
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class Entry(val body: String) {
    object Storage : ObjectDataModel<Entry, Storage>(mappedLayout("Entry")) {
        val body by dtoString(index = 1u, getter = Entry::body)
    }
}

private object Additional : RootDataModel<Additional>() {
    val label by string(1u)
}

class StoreTest {
    private val notes = Entry.Storage.dataset(10u, "notes", View<Entry, Entry> { it })
    private val key = Key<Entry>("one")
    private val first = Write(RequestId("create"), key, Revision.New, Entry("first"))

    @Test
    fun datasetKeepsItsOwnHistoryAndReplaysAcrossReopen() {
        val dir = createTempDirectory("maryk-dataset").toFile()
        fun open() = Store.open(listOf(notes)) { roots ->
            RocksDBDataStore.open(relativePath = dir.absolutePath, dataModelsById = roots + (42u to Additional),
                keepAllVersions = true, keepUpdateHistoryIndex = true)
        }
        try {
            open().use { store ->
                val repository = store.repository(notes)
                assertEquals(Outcome.Processed(Commit.Accepted(Revision(1))), repository.commit(first, "writer"))
                val next = Write(RequestId("edit"), key, Revision(1), Entry("updated"))
                assertEquals(Outcome.Processed(Commit.Accepted(Revision(2))), repository.commit(next, "writer"))
                assertEquals(Outcome.Processed(Commit.Conflict(Revision(2))),
                    repository.commit(next.copy(requestId = RequestId("stale")), "writer"))
            }
            open().use { store ->
                val repository = store.repository(notes)
                assertEquals(Outcome.Processed(Commit.Accepted(Revision(1), replay = true)), repository.commit(first, "writer"))
                assertEquals(Outcome.Processed(Commit.ReusedId), repository.commit(first.copy(value = Entry("different")), "writer"))
                assertEquals(listOf("first", "updated"), repository.changes(Cursor.Start).map { it.value.body })
                assertEquals(repository.find(key), repository.changes(Cursor(1)).single())
                assertTrue(repository.changes(Cursor(2)).isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cannotReplaceTheReceiptRootOrDisableHistory() {
        assertFailsWith<IllegalArgumentException> {
            Store.open(listOf(notes)) { roots ->
                InMemoryDataStore.open(dataModelsById = roots + (1u to Additional), keepUpdateHistoryIndex = true)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            Store.open(listOf(notes)) { roots ->
                InMemoryDataStore.open(dataModelsById = roots, keepUpdateHistoryIndex = false)
            }
        }
    }
}
