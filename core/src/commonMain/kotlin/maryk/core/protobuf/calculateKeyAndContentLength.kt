package maryk.core.protobuf

import maryk.core.extensions.bytes.calculateVarByteLength
import maryk.core.protobuf.WireType.LENGTH_DELIMITED

/**
 * Calculate key and content length for ProtoBuf encoding
 * Pass [wireType], [index] and [contentLengthCalculator] to calculate length
 * Values will be cached in [cacher]
 */
internal inline fun calculateKeyAndContentLength(
    wireType: WireType,
    index: UInt,
    cacher: WriteCacheWriter,
    contentLengthCalculator: () -> Int
): Int {
    var totalByteLength = 0
    totalByteLength = totalByteLength.addProtoByteLength(ProtoBuf.calculateKeyLength(index))

    if (wireType == LENGTH_DELIMITED) {
        val length = cacher.cacheLength(contentLengthCalculator)
        totalByteLength = totalByteLength.addProtoByteLength(length)
        totalByteLength = totalByteLength.addProtoByteLength(length.calculateVarByteLength())
    } else {
        // calculate field length
        totalByteLength = totalByteLength.addProtoByteLength(contentLengthCalculator())
    }
    return totalByteLength
}

internal fun Int.addProtoByteLength(addend: Int): Int {
    require(addend >= 0) { "Proto length cannot be negative: $addend" }
    require(this <= Int.MAX_VALUE - addend) { "Proto length exceeds Int range" }
    return this + addend
}
