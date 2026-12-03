package maryk.datastore.rocksdb.processors.helpers

import maryk.core.clock.HLC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VersionBytesConvertersTest {
    @Test
    fun readsUnsignedVersionsAtAnOffsetInBothStorageOrders() {
        for (version in listOf(0uL, 1uL, 0x0102030405060708uL, 1uL shl 63, ULong.MAX_VALUE)) {
            val prefix = byteArrayOf(3, 5, 7)
            assertEquals(version, (prefix + HLC.toStorageBytes(HLC(version)) + 11.toByte()).readVersionBytes(prefix.size))
            assertEquals(version, (prefix + version.toReversedVersionBytes() + 11.toByte()).readReversedVersionBytes(prefix.size))
        }
    }

    @Test
    fun readsVersionBytesWithBoundsChecks() {
        val version = 123456789uL
        val bytes = version.toReversedVersionBytes()

        assertEquals(version, bytes.readReversedVersionBytes())

        assertFailsWith<IllegalArgumentException> {
            byteArrayOf(1, 2, 3).readVersionBytes()
        }
        assertFailsWith<IllegalArgumentException> {
            byteArrayOf(1, 2, 3).readReversedVersionBytes()
        }
        assertFailsWith<IllegalArgumentException> {
            bytes.readVersionBytes(-1)
        }
        assertFailsWith<IllegalArgumentException> {
            bytes.readReversedVersionBytes(1)
        }
    }
}
