package maryk.core.protobuf

import maryk.core.protobuf.BoundedProtoBufReader.Companion.MAX_PROTOBUF_FRAME_DEPTH
import maryk.lib.exceptions.ParseException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BoundedProtoBufReaderTest {
    @Test
    fun nestedFramesHaveABudgetIndependentOfByteLength() {
        var frame = BoundedProtoBufReader.create({ 42 }, 1, "truncated")
        repeat(MAX_PROTOBUF_FRAME_DEPTH - 1) {
            frame = BoundedProtoBufReader.create(frame.read, 1, "truncated")
        }

        assertFailsWith<ParseException> {
            BoundedProtoBufReader.create(frame.read, 0, "truncated")
        }
        assertEquals(42.toByte(), frame.read())
    }

    @Test
    fun siblingFramesDoNotConsumeNestingBudget() {
        val frame = BoundedProtoBufReader.create({ 0 }, MAX_PROTOBUF_FRAME_DEPTH + 1, "truncated")
        repeat(MAX_PROTOBUF_FRAME_DEPTH + 1) {
            assertEquals(0.toByte(), BoundedProtoBufReader.create(frame.read, 1, "truncated").read())
        }
        assertEquals(0, frame.remaining)
    }
}
