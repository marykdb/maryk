package maryk.datastore.test

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class OrderedReplayTraceTest {
    @Test
    fun generatedTracesCanBeReplayedExactly() {
        for (seed in listOf(0, 17, 343, 20261129)) {
            val trace = OrderedReplayTrace.generate(seed)
            assertEquals(trace, OrderedReplayTrace.generate(seed))
            assertEquals(trace, OrderedReplayTrace.decode(trace.encode()))
        }
    }

    @Test
    fun minimizationKeepsOnlyCommandsAndCutRequiredForTheFailure() = runTest {
        val original = OrderedReplayTrace.decode("17/2/a0:1,d1:2,m2:0/r2:3,a3:1,m0:2")
        val minimized = minimizeOrderedReplayTrace(original) { candidate ->
            candidate.cutAfterRows > 0 &&
                candidate.beforeOpening.any { it.kind == ReplayEditKind.Recreate } &&
                candidate.atCut.any { it.kind == ReplayEditKind.Rank }
        }
        assertEquals("17/1/d1:2/r2:3", minimized.encode())
    }
}
