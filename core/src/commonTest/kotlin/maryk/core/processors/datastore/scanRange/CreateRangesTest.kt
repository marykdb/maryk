package maryk.core.processors.datastore.scanRange

import maryk.core.exceptions.RequestException
import maryk.core.query.orders.Direction.ASC
import maryk.core.query.orders.Direction.DESC
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CreateRangesTest {
    @Test
    fun emptyAlternativesEliminateTheWholeProduct() {
        val builder = ScanRangeBuilder()
        builder.append(byteArrayOf(1))
        builder.append(emptyList())
        assertTrue(builder.build(keySize = 4).isEmpty())
    }

    @Test
    fun dropsRangesBeforeStartKey() {
        val ranges = ScanRangeBuilder().apply {
            append(listOf(byteArrayOf(1), byteArrayOf(3), byteArrayOf(5)))
        }.build(startKey = byteArrayOf(4))
        assertContentEquals(byteArrayOf(5), ranges.single().start)
        assertContentEquals(byteArrayOf(5), ranges.single().end)
    }

    @Test
    fun clampsOnlyTheContainingRangeToStartKey() {
        val ranges = ScanRangeBuilder().apply {
            append(listOf(byteArrayOf(1), byteArrayOf(4)))
            lower = byteArrayOf(1)
            upper = byteArrayOf(3)
        }.build(startKey = byteArrayOf(1, 2))

        assertEquals(2, ranges.size)
        assertContentEquals(byteArrayOf(1, 2), ranges.first().start)
        assertContentEquals(byteArrayOf(1, 3), ranges.first().end)
        assertContentEquals(byteArrayOf(4, 1), ranges.last().start)
        assertContentEquals(byteArrayOf(4, 3), ranges.last().end)
    }

    @Test
    fun keepsUnboundedRangeAfterStartKey() {
        val ranges = ScanRangeBuilder().apply { lower = byteArrayOf(1) }.build(startKey = byteArrayOf(4))
        assertContentEquals(byteArrayOf(4), ranges.single().start)
        assertContentEquals(byteArrayOf(), ranges.single().end)
    }

    @Test
    fun computesOnlyRequestedCombinationsInStorageOrder() {
        val choices = (0..255).map { byteArrayOf(it.toByte()) }
        val builder = ScanRangeBuilder().apply {
            append(choices)
            append(byteArrayOf(42))
            append(choices)
            append(choices)
        }
        val ranges = builder.build(keySize = 5)
        assertEquals(16_777_216, ranges.size)
        assertContentEquals(byteArrayOf(0, 42, 0, 0, 0), ranges.first().start)
        assertContentEquals(byteArrayOf(5, 42, 6, 7, 0), ranges[0x050607].start)
        assertContentEquals(byteArrayOf(5, 42, 6, 7, -1), ranges[0x050607].end)
        assertContentEquals(byteArrayOf(-1, 42, -1, -1, -1), ranges.last().end)
        assertEquals(ranges.first(), ranges.first())
        assertEquals(ranges.last().hashCode(), ranges.last().hashCode())
        val plan = KeyScanRanges(ranges, null, null, true, 5, emptyList(), null, 0u)
        val boundary = byteArrayOf(5, 42, 6, 7, 42)
        val ascending = plan.rangesForScan(ASC, boundary)
        val descending = plan.rangesForScan(DESC, boundary)
        assertEquals(ranges.size - 0x050607, ascending.remaining)
        assertEquals(0x050608, descending.remaining)
        assertEquals(ascending.next(), descending.next())
        assertEquals(ranges[0x050606], descending.next())
        assertTrue(plan.keyWithinRanges(byteArrayOf(1) + boundary, 1))
        assertFalse(plan.rangesForScan(DESC, byteArrayOf(0, 0, 0, 0, 0)).hasNext())
        val far = byteArrayOf(0, 100, 42, 0, 1, 0, 0)
        ascending.skipTo(far, 1, 5)
        far.fill(0) // Simulate a backend reusing its iterator buffer.
        assertEquals(ranges[0x640001], ascending.next())
        ascending.skipTo(boundary)
        assertEquals(ranges[0x640002], ascending.next())
        descending.skipTo(ranges[1].start)
        assertEquals(ranges[1], descending.next())
        assertEquals(ranges[0], descending.next())
        assertFalse(descending.hasNext())
        assertFailsWith<NoSuchElementException> { descending.next() }
        assertFailsWith<IndexOutOfBoundsException> { ranges[ranges.size] }
        assertFailsWith<IndexOutOfBoundsException> { ranges[-1] }
    }

    @Test
    fun cursorCanFallBetweenOrInsideVariableLengthPartitions() {
        val ranges = ScanRangeBuilder().apply {
            append(listOf(byteArrayOf(1, 0), byteArrayOf(2, 1, 0), byteArrayOf(3, 0)))
            lower = byteArrayOf(1)
            upper = byteArrayOf(5)
        }.build()
        val keyPlan = KeyScanRanges(emptyList(), null, null, true, 1, emptyList(), null, 0u)
        val plan = IndexableScanRanges(ranges, keyScanRange = keyPlan)
        assertTrue(plan.containsIndexValue(byteArrayOf(42, 2, 1, 0, 4, 99), 4, offset = 1))
        assertFalse(plan.containsIndexValue(byteArrayOf(2, 1, 0, 6), 4))
        assertEquals(ranges[1], plan.rangesForScan(DESC, byteArrayOf(2, 2)).next())
        assertEquals(ranges[1], plan.rangesForScan(ASC, byteArrayOf(2, 1, 0, 2)).next())
    }

    @Test
    fun contradictoryFinalBoundsRetainTheFixedKeyPrefix() {
        val builder = ScanRangeBuilder().apply {
            append(byteArrayOf(3, 5))
            lower = byteArrayOf(1, 4)
            upper = byteArrayOf(1, 2)
        }
        assertTrue(builder.build(keySize = 4).isEmpty())
        assertEquals(3u, builder.equalBytes)
    }

    @Test
    fun openIntervalsWithNoRepresentableKeyEliminateAllPartitions() {
        val choices = (0..255).map { byteArrayOf(it.toByte()) }
        fun plan(upperByte: Byte, keySize: Int?) = ScanRangeBuilder().apply {
            repeat(3) { append(choices) }
            lower = byteArrayOf(1)
            upper = byteArrayOf(upperByte)
            startInclusive = false
            endInclusive = false
        }.build(keySize = keySize)

        assertTrue(plan(1, null).isEmpty())
        assertTrue(plan(1, 4).isEmpty())
        assertTrue(plan(2, 4).isEmpty())
        assertEquals(16_777_216, plan(3, 4).size)
        // Variable-width suffixes can still fall between adjacent byte values.
        assertEquals(16_777_216, plan(2, null).size)
    }

    @Test
    fun rejectsRangeCountOverflowBeforeExpanding() {
        val choices = (0..255).map { byteArrayOf(it.toByte()) }
        val builder = ScanRangeBuilder().apply { repeat(4) { append(choices) } }
        assertFailsWith<RequestException> { builder.build() }
    }

    @Test
    fun inclusiveUpperBoundsCarryAcrossTheFinalComponent() {
        val ranges = ScanRangeBuilder().apply {
            append(listOf(byteArrayOf(1), byteArrayOf(-1)))
            upper = byteArrayOf(-1)
            afterUpperPrefix = true
            endInclusive = false
        }.build()
        assertContentEquals(byteArrayOf(2, 0), ranges.first().end)
        assertContentEquals(byteArrayOf(), ranges.last().end)
    }
}
