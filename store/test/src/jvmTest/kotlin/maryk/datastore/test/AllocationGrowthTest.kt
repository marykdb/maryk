package maryk.datastore.test

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFailsWith

class AllocationGrowthTest {
    @Volatile private var output: Any? = null

    @Test fun catchesUnregisteredScratchSpaceEvenWhenNothingEscapes() = runBlocking {
        suspend fun measure(size: Int) = allocationFloor {
            output = Array(size) { ByteArray(256) }
            output = null
        }
        val baseline = measure(16)
        val large = measure(512)
        assertFailsWith<AssertionError> { checkAllocationGrowth("synthetic", baseline, large) }
        Unit
    }
}
