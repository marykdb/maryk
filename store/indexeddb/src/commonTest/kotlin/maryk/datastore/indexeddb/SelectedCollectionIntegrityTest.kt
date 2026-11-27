package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.core.models.graph
import maryk.core.properties.references.dsl.at
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.responses.statuses.AddSuccess
import maryk.datastore.indexeddb.processors.decodeCurrentSnapshot
import maryk.datastore.indexeddb.processors.encodeCurrentSnapshot
import maryk.datastore.test.SelectedCollectionRecord
import maryk.datastore.test.assertSelectedCollectionCountIntegrity
import maryk.datastore.test.assertSelectedEmbeddedMarkerIntegrity
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class SelectedCollectionIntegrityTest {
    @Test
    fun missingFinalListItemIsRejectedWhenTheListIsSelected() = runTest {
        withStore { store ->
            assertSelectedCollectionCountIntegrity(store) { key, qualifier ->
                val (meta, rows) = decodeCurrentSnapshot(requireNotNull(store.byteStore.get("k:1", key.bytes)))
                store.byteStore.put("k:1", key.bytes, encodeCurrentSnapshot(meta, rows.filterNot { it.first.contentEquals(qualifier) }))
            }
        }
    }

    @Test
    fun missingEmbeddedMarkerIsRejectedWhenTheBranchIsSelected() = runTest {
        withStore { store ->
            assertSelectedEmbeddedMarkerIntegrity(store) { key, qualifier ->
                val (meta, rows) = decodeCurrentSnapshot(requireNotNull(store.byteStore.get("k:1", key.bytes)))
                store.byteStore.put("k:1", key.bytes, encodeCurrentSnapshot(meta, rows.filterNot { it.first.contentEquals(qualifier) }))
            }
        }
    }

    @Test
    fun overlongCountCannotAliasACanonicalCurrentCollectionCount() = runTest {
        withStore { store ->
            val model = SelectedCollectionRecord
            val added = assertIs<AddSuccess<SelectedCollectionRecord>>(store.execute(
                model.add(model.create { lists with mapOf("a" to listOf("first", "second")) }),
            ).statuses.single())
            val key = added.key.bytes
            val (meta, rows) = decodeCurrentSnapshot(requireNotNull(store.byteStore.get("k:1", key)))
            val count = model.ref { lists at "a" }.toStorageByteArray()
            check(rows.any { (qualifier, _) -> qualifier.contentEquals(count) })
            store.byteStore.put("k:1", key, encodeCurrentSnapshot(meta, rows.map { (qualifier, value) ->
                qualifier to if (qualifier.contentEquals(count)) value + 0.toByte() else value
            }))
            assertFailsWith<StorageException> { store.execute(model.get(added.key, select = model.graph { listOf(lists) })) }
        }
    }

    private suspend fun withStore(check: suspend (IndexedDbDataStore) -> Unit) {
        installIndexedDbForTests()
        val store = IndexedDbDataStore.open("selected-collection-${Random.nextInt()}", mapOf(1u to SelectedCollectionRecord))
        try {
            check(store)
        } finally {
            store.close()
        }
    }
}
