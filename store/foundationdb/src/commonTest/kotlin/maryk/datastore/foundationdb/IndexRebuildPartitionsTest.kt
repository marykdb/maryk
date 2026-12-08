package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import maryk.foundationdb.Range
import maryk.lib.extensions.compare.compareTo
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IndexRebuildPartitionsTest {
    @Test
    fun saturatedPagesKeepPartitionsDistributedAcrossTheWholeSource() = runTest {
        val keysPrefix = byteArrayOf(1)
        val sourcePrefix = byteArrayOf(2)
        val sourceRange = Range.startsWith(sourcePrefix)
        for ((shards, maximumPartitionWidth) in listOf(1024 to 9, 4096 to 36)) {
            val splitPoints = (1 until shards).map { sourcePrefix + recordKey(it) }
            val cursors = mutableListOf<Int>()
            val partitions = partitionIndexRebuild(keysPrefix, 2, listOf(sourcePrefix), listOf(page(sourceRange, splitPoints))) { range ->
                assertContentEquals(sourceRange.end, range.end)
                cursors += recordOrdinal(range.begin)
                page(range, splitPoints)
            }
            assertEquals((INDEX_REBUILD_SPLIT_POINT_LIMIT until shards step INDEX_REBUILD_SPLIT_POINT_LIMIT).toList(), cursors)
            assertEquals(MAX_INDEX_REBUILD_PARTITIONS, partitions.size)
            assertContentEquals(keysPrefix, partitions.first().begin)
            assertContentEquals(Range.startsWith(keysPrefix).end, partitions.last().end)
            partitions.zipWithNext().forEach { (left, right) -> assertContentEquals(left.end, right.begin) }
            val boundaries = listOf(0) + partitions.drop(1).map { recordOrdinal(it.begin) } + shards
            val largestPartition = boundaries.zipWithNext { begin, end -> end - begin }.max()
            assertTrue(largestPartition <= maximumPartitionWidth, "Largest of ${partitions.size} partitions spans $largestPartition of $shards shards")
        }
    }

    @Test
    fun resumeUsesTheRawPointAndCombinesCurrentAndHistoricRecordBoundaries() = runTest {
        val keysPrefix = byteArrayOf(1)
        val currentPrefix = byteArrayOf(2)
        val historicPrefix = byteArrayOf(3)
        val historicPoints = (0..256).map { historicPrefix + recordKey(1) + recordKey(it) } +
            listOf(historicPrefix + recordKey(2), historicPrefix + recordKey(3))
        val current = page(Range.startsWith(currentPrefix), listOf(currentPrefix + recordKey(2)))
        val historic = page(Range.startsWith(historicPrefix), historicPoints)
        var continuations = 0
        val partitions = partitionIndexRebuild(keysPrefix, 2, listOf(currentPrefix, historicPrefix), listOf(current, historic)) { range ->
            continuations++
            assertContentEquals(historicPoints[255], range.begin)
            assertContentEquals(Range.startsWith(historicPrefix).end, range.end)
            page(range, historicPoints)
        }
        assertEquals(1, continuations)
        assertEquals(listOf(1, 2, 3), partitions.drop(1).map { recordOrdinal(it.begin) })
    }

    private fun page(range: Range, points: List<ByteArray>) = buildList {
        add(range.begin)
        addAll(points.asSequence().filter { it.compareTo(range.begin) > 0 && it.compareTo(range.end) < 0 }
            .take(INDEX_REBUILD_SPLIT_POINT_LIMIT))
        add(range.end)
    }

    private fun recordKey(ordinal: Int) = byteArrayOf((ordinal ushr 8).toByte(), ordinal.toByte())

    private fun recordOrdinal(key: ByteArray) = ((key[1].toInt() and 0xff) shl 8) or (key[2].toInt() and 0xff)
}
