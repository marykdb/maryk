package maryk.core.properties.definitions.index

import maryk.core.properties.types.GeoBounds

const val MAX_GEOHASH_COVER_CELLS = 256

/**
 * Cover [bounds] using byte-aligned geohash prefixes compatible with [GeoHash].
 * Precision is reduced until at most [maxCells] prefixes are needed.
 */
fun GeoHash.coveringPrefixes(
    bounds: GeoBounds,
    maxCells: Int = MAX_GEOHASH_COVER_CELLS,
): List<ByteArray> {
    require(maxCells > 0) { "Maximum cells must be positive" }
    require(bounds.south <= bounds.north) { "South bound must not exceed north bound" }

    var precision = precisionBits.toInt() / 8 * 8
    while (precision >= 8) {
        val latitudeBits = precision / 2
        val longitudeBits = precision - latitudeBits
        val southIndex = coordinateIndex(bounds.south, -90.0, 90.0, latitudeBits)
        val northIndex = coordinateIndex(bounds.north, -90.0, 90.0, latitudeBits)
        val longitudeRanges = longitudeRanges(bounds.west, bounds.east, longitudeBits)
        val count = longitudeRanges.sumOf { it.last - it.first + 1 } *
            (northIndex - southIndex + 1)

        if (count <= maxCells) {
            return buildList(count.toInt()) {
                for (latitudeIndex in southIndex..northIndex) {
                    longitudeRanges.forEach { longitudeRange ->
                        for (longitudeIndex in longitudeRange) {
                            add(interleave(longitudeIndex, longitudeBits, latitudeIndex, latitudeBits, precision))
                        }
                    }
                }
            }
        }
        precision -= 8
    }
    return emptyList()
}

private fun longitudeRanges(west: Double, east: Double, bits: Int): List<LongRange> {
    val westIndex = coordinateIndex(west, -180.0, 180.0, bits)
    val eastIndex = coordinateIndex(east, -180.0, 180.0, bits)
    return if (west <= east) {
        listOf(westIndex..eastIndex)
    } else if (westIndex == eastIndex) {
        // A wrapped interval ending in its starting cell covers every column.
        listOf(0L until (1L shl bits))
    } else {
        listOf(westIndex until (1L shl bits), 0L..eastIndex)
    }
}

private fun coordinateIndex(value: Double, minimum: Double, maximum: Double, bits: Int): Long {
    require(value.isFinite() && value in minimum..maximum) { "Coordinate is outside its valid bounds" }
    // Match GeoPoint.geoHashBits at splits, where scaling and flooring can round across the boundary.
    var lower = minimum
    var upper = maximum
    var index = 0L
    repeat(bits) {
        val middle = (lower + upper) / 2
        index = index shl 1
        if (value >= middle) {
            index++
            lower = middle
        } else {
            upper = middle
        }
    }
    return index
}

private fun interleave(
    longitudeIndex: Long,
    longitudeBits: Int,
    latitudeIndex: Long,
    latitudeBits: Int,
    precision: Int,
): ByteArray {
    val output = ByteArray(precision / 8)
    var longitudeBit = longitudeBits - 1
    var latitudeBit = latitudeBits - 1
    repeat(precision) { outputBit ->
        val bit = if (outputBit % 2 == 0) {
            (longitudeIndex shr longitudeBit--).toInt() and 1
        } else {
            (latitudeIndex shr latitudeBit--).toInt() and 1
        }
        if (bit == 1) {
            output[outputBit / 8] =
                (output[outputBit / 8].toInt() or (1 shl (7 - outputBit % 8))).toByte()
        }
    }
    return output
}
