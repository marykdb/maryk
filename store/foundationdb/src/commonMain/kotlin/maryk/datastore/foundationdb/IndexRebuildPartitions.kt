package maryk.datastore.foundationdb

import maryk.foundationdb.Range
import maryk.lib.extensions.compare.compareTo
import maryk.lib.extensions.compare.matchesRangePart

internal const val MAX_INDEX_REBUILD_PARTITIONS = 128
internal const val INDEX_REBUILD_SPLIT_POINT_LIMIT = 256
private const val MAX_RETAINED_SPLIT_POINTS = 1024

internal suspend fun partitionIndexRebuild(
    keysPrefix: ByteArray,
    keySize: Int,
    sourcePrefixes: List<ByteArray>,
    firstPages: List<List<ByteArray>>,
    readNextPage: suspend (Range) -> List<ByteArray>,
): List<Range> {
    val points = ArrayList<ByteArray>()
    var ordinal = 0L
    var stride = 1L
    for (source in sourcePrefixes.indices) {
        val prefix = sourcePrefixes[source]
        val keyEnd = prefix.size + keySize
        val sourceEnd = Range.startsWith(prefix).end
        var page = firstPages[source]
        var previousRecord: ByteArray? = null
        while (true) {
            // The first and last entries are the requested bounds, even when the response is capped.
            for (index in 1 until page.lastIndex) {
                val point = page[index]
                if (point.size < keyEnd || !point.matchesRangePart(0, prefix)) continue
                if (previousRecord?.matchesRangePart(prefix.size, point, offset = prefix.size, length = keySize) == true) continue
                previousRecord = point

                val position = ordinal++
                if (position % stride != 0L) continue
                if (points.size == MAX_RETAINED_SPLIT_POINTS) {
                    // Thin the existing sample and use the same stride for the rest of the scan.
                    val retained = points.size / 2
                    for (sample in 0 until retained) points[sample] = points[2 * sample]
                    points.subList(retained, points.size).clear()
                    stride *= 2
                    if (position % stride != 0L) continue
                }
                val boundary = keysPrefix.copyOf(keysPrefix.size + keySize)
                point.copyInto(boundary, keysPrefix.size, prefix.size, keyEnd)
                points += boundary
            }
            if (page.size < INDEX_REBUILD_SPLIT_POINT_LIMIT + 2) break
            // Resume at the last interior key, before projecting it to a whole-record boundary.
            val cursor = page[page.lastIndex - 1]
            check(cursor.compareTo(page.first()) > 0 && cursor.compareTo(sourceEnd) < 0) {
                "FoundationDB index rebuild split-point cursor did not advance"
            }
            page = readNextPage(Range(cursor, sourceEnd))
        }
    }

    val keyRange = Range.startsWith(keysPrefix)
    points.sortWith { first, second -> first.compareTo(second) }
    val distinctPoints = ArrayList<ByteArray>(points.size)
    for (point in points) {
        if (point.compareTo(keyRange.begin) > 0 && point.compareTo(keyRange.end) < 0 &&
            distinctPoints.lastOrNull()?.contentEquals(point) != true
        ) distinctPoints += point
    }
    val count = minOf(distinctPoints.size, MAX_INDEX_REBUILD_PARTITIONS - 1)
    val boundaries = buildList(count + 2) {
        add(keyRange.begin)
        repeat(count) { index -> add(distinctPoints[index * distinctPoints.size / count]) }
        add(keyRange.end)
    }
    return boundaries.zipWithNext { begin, end -> Range(begin, end) }
}
