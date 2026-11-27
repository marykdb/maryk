package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ServerFail
import maryk.core.values.IsValuesGetter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private object IndexedRecord : RootDataModel<IndexedRecord>(indexes = {
    val reference = IndexedRecord.name.ref()
    listOf(object : IsIndexable by reference {
        override fun toStorageByteArraysForIndex(values: IsValuesGetter, key: ByteArray?): List<ByteArray> {
            check(values[reference] != IndexedRecord.rejectedValue)
            return reference.toStorageByteArraysForIndex(values, key)
        }
    })
}) {
    val name by string(1u, unique = true)
    var rejectedValue = "changed"
}

class FailedIndexMutationTest {
    @Test
    fun failedIndexEncodingPreservesRecordAndUniqueOwnership() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to IndexedRecord),
            keepAllVersions = true, keepUpdateHistoryIndex = true)
        try {
            val added = assertIs<AddSuccess<IndexedRecord>>(store.execute(IndexedRecord.add(
                IndexedRecord.create { name with "original" }
            )).statuses.single())
            assertIs<ServerFail<IndexedRecord>>(store.execute(IndexedRecord.change(added.key.change(
                Change(IndexedRecord.name.ref() with "changed")
            ))).statuses.single())
            IndexedRecord.rejectedValue = "original"
            assertIs<ServerFail<IndexedRecord>>(store.execute(IndexedRecord.delete(added.key, hardDelete = true)).statuses.single())
            val owner = store.execute(IndexedRecord.scan(where = Equals(IndexedRecord.name.ref() with "original"))).values.single()
            assertEquals(added.key, owner.key)
            assertEquals(added.version, owner.lastVersion)
            assertEquals(listOf(added.version), store.execute(IndexedRecord.getUpdateHistory(added.key)).updates.map { it.version })
        } finally {
            IndexedRecord.rejectedValue = "changed"
            store.close()
        }
    }
}
