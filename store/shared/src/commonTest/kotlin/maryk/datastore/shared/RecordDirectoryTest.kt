package maryk.datastore.shared

import maryk.core.exceptions.StorageException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RecordDirectoryTest {
    @Test
    fun onlyMissingDirectoryEntriesNeedPrimaryReads() {
        val key = byteArrayOf(1)
        var probes = 0
        fun hasRows(): Boolean {
            probes++
            return true
        }
        checkRecordDirectory(key, directoryPresent = true, ::hasRows)
        assertEquals(0, probes)
        assertFailsWith<StorageException> { checkRecordDirectory(key, directoryPresent = false, ::hasRows) }
        assertEquals(1, probes)
        checkRecordDirectory(key, directoryPresent = false, { false })
    }
}
