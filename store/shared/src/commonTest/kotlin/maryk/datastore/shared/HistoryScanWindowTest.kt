package maryk.datastore.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.test.models.SimpleMarykModel

class HistoryScanWindowTest {
    private fun key(id: Int) = SimpleMarykModel.key(ByteArray(SimpleMarykModel.Meta.keyByteSize).apply {
        this[lastIndex - 1] = (id shr 8).toByte()
        this[lastIndex] = id.toByte()
    })

    @Test fun repeatedRevisionsJustBeyondCacheCapacityReuseFilteredKeys() {
        val window = HistoryScanWindow<SimpleMarykModel>(3, mutableListOf(), mutableMapOf(), mutableListOf(), mutableSetOf())
        val records = List(257, ::key)
        var checks = 0
        repeat(100) {
            for (record in records) if (record !in window) {
                checks++
                window.reject(record)
            }
            assertTrue(records.count { it in window } <= 256)
        }
        assertTrue(checks < 1000, "Repeated filter checks: $checks")
    }

    @Test fun largeTieRetainsOnlyTheWinningSuffixAndEarlierRevisions() {
        val keys = mutableListOf<Key<SimpleMarykModel>>()
        val versions = mutableMapOf<Key<SimpleMarykModel>, ULong>()
        val updates = mutableListOf<IsUpdateResponse<SimpleMarykModel>>()
        val seen = mutableSetOf<Key<SimpleMarykModel>>()
        val window = HistoryScanWindow(3, keys, versions, updates, seen)
        repeat(4096) { window.reject(key(5000 + it)) }
        assertEquals(256, (5000..9095).count { key(it) in window })
        assertTrue(key(9095) in window)
        assertTrue(seen.isEmpty())
        repeat(4096) { id ->
            val version = if (id == 0) 9uL else 8uL
            val index = window.add(key(id), version)
            assertEquals(id, index)
            updates += ChangeUpdate(key(id), version, index, emptyList())
            assertTrue(maxOf(keys.size, versions.size, updates.size, seen.size) <= 6)
        }
        window.finish()
        assertEquals(listOf(key(0), key(4095), key(4094)), keys)
        assertEquals(keys.toSet(), seen)
        assertEquals(seen, versions.keys)
        assertEquals(seen, updates.map { (it as ChangeUpdate).key }.toSet())
    }
}
