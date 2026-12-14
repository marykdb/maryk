package maryk.datastore.shared

import maryk.core.properties.types.Bytes
import maryk.core.query.orders.Direction
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IndexScanPositionsTest {
    @Test
    fun onlyCompletedPositionsCanBeSkipped() {
        for (direction in Direction.entries) {
            val earlier = if (direction == Direction.ASC) 1 else 3
            val later = if (direction == Direction.ASC) 3 else 1
            val positions = IndexScanPositions<Int>(direction, Bytes(byteArrayOf(2)))
            val next = byteArrayOf(9, later.toByte())
            assertFalse(positions.matches(1, next, 1, byteArrayOf(earlier.toByte())))
            assertTrue(1 in positions)
            assertFalse(positions.matches(2, next, 1, null))
            assertFalse(2 in positions)
            assertFalse(positions.matches(3, byteArrayOf(2), 0, byteArrayOf(later.toByte())))
            assertFalse(3 in positions)
            assertTrue(positions.matches(3, next, 1, byteArrayOf(later.toByte())))
            assertTrue(positions.add(3))
            repeat(512) { key ->
                assertFalse(positions.matches(key + 4, next, 1, byteArrayOf(earlier.toByte())))
            }
            assertTrue(3 in positions)
            assertFalse(positions.add(3))
            assertFalse(1 in positions)
        }
    }
}
