package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.StorageException
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith

class PrimaryDirectoryCheckTest {
    @Test
    fun detectsPrimaryRowsBeforeBetweenAndAfterDirectoryKeys() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("maryk-primary-gaps-${Random.nextInt()}", setOf("t:1", "c:1"))
        try {
            val known = listOf(byteArrayOf(16), byteArrayOf(32))
            suspend fun verify() {
                val check = PrimaryDirectoryCheck(store, 1u, keySize = 1)
                known.asReversed().forEach { check.includeDirectoryKey(it) }
                check.finish()
            }

            for (key in known) {
                store.put("t:1", createTableRowKey(key, byteArrayOf(1)), byteArrayOf())
                store.put("c:1", createChangeLogRowKey(key, 1uL), byteArrayOf())
            }
            // A bare owner prefix is not a primary table cell. The gap still
            // has to be checked for canonical rows following this key.
            store.put("t:1", createObjectRowKeyPrefix(byteArrayOf(0)), byteArrayOf())
            verify()
            for (key in listOf(byteArrayOf(0), byteArrayOf(24), byteArrayOf(-1))) {
                val cell = createTableRowKey(key, byteArrayOf(1))
                store.put("t:1", cell, byteArrayOf())
                assertFailsWith<StorageException> { verify() }
                store.delete("t:1", cell)

                val change = createChangeLogRowKey(key, 1uL)
                store.put("c:1", change, byteArrayOf())
                assertFailsWith<StorageException> { verify() }
                store.delete("c:1", change)
            }
            verify()
        } finally {
            store.close()
        }
    }
}
