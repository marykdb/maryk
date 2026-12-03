package maryk.datastore.rocksdb.processors.helpers

import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.DBIterator
import maryk.lib.extensions.compare.matchesRange
import maryk.lib.extensions.compare.matchesRangePart

/** Find historic qualifiers on [iterator] for [key] */
internal fun DBIterator.historicQualifierRetriever(
    key: Key<*>,
    toVersion: ULong,
    maxVersions: UInt,
    firstQualifier: ByteArray? = null,
    handleVersion: (ULong) -> Unit
): (((Int) -> Byte, Int) -> Unit) -> Boolean {
    val keyBytes = key.bytes
    val offset = keyBytes.size
    var lastQualifier: ByteArray? = null
    var lastQualifierLength = 0
    var counter = 0u
    var olderVersionsSkipped = 0
    var newerQualifier: ByteArray? = null
    var newerVersionsSkipped = 0
    val toVersionBytes = toVersion.toReversedVersionBytes()
    var seekAfter: ByteArray? = null
    var prefetchedQualifier = firstQualifier

    return { resultHandler ->
        var found = false
        qualifierFinder@while (true) {
            val pending = prefetchedQualifier
            val qualifier = if (pending == null) {
                val nextQualifier = seekAfter
                seekAfter = null
                if (nextQualifier == null) next() else seek(nextQualifier)
                if (!isValid()) break
                key()
            } else {
                prefetchedQualifier = null
                pending
            }
            if (!qualifier.matchesRangePart(0, keyBytes)) {
                break
            }
            val versionOffset = qualifier.size - toVersionBytes.size
            if (versionOffset < offset) {
                continue@qualifierFinder
            }
            val currentLastQualifier = lastQualifier
            if (currentLastQualifier != null && qualifier.matchesRange(offset, currentLastQualifier, versionOffset - offset, offset, lastQualifierLength)) {
                if (counter >= maxVersions) {
                    if (++olderVersionsSkipped == LINEAR_VERSION_STEPS) {
                        // Seek to the oldest possible version of this exact qualifier.
                        // The version comparator keeps its child qualifiers after it.
                        seekAfter = qualifier.apply { fill(-1, versionOffset) }
                    }
                    continue@qualifierFinder
                }
            } else {
                counter = 0u
                olderVersionsSkipped = 0
            }

            val version = qualifier.readReversedVersionBytes(versionOffset)
            if (version <= toVersion) {
                found = true
                newerQualifier = null
                newerVersionsSkipped = 0

                lastQualifier = qualifier
                lastQualifierLength = versionOffset - offset

                handleVersion(version)

                resultHandler({ qualifier[offset+it] }, lastQualifierLength)

                counter++
                break
            } else {
                val previous = newerQualifier
                if (previous != null && qualifier.matchesRange(
                        offset, previous, versionOffset - offset, offset, previous.size - VERSION_BYTE_SIZE - offset,
                    )
                ) {
                    if (++newerVersionsSkipped == LINEAR_VERSION_STEPS) {
                        // This skipped key is unused by the decoder and can supply the seek buffer.
                        seekAfter = qualifier.apply { toVersionBytes.copyInto(this, versionOffset) }
                        newerQualifier = null
                        newerVersionsSkipped = 0
                    }
                } else {
                    newerQualifier = qualifier
                    newerVersionsSkipped = 1
                }
                continue
            }
        }

        found
    }
}

private const val LINEAR_VERSION_STEPS = 4
