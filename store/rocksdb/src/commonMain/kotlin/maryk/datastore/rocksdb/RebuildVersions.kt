package maryk.datastore.rocksdb

import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.lib.extensions.compare.matchesRangePart

/**
 * Historic cells are ordered by qualifier, then newest first. Collect a bounded
 * prefix of distinct revisions across qualifiers. Validate every cell on the
 * first pass, before publishing any rows. Deep histories resume within each
 * qualifier using the inverted version suffix.
 */
internal fun DBIterator.forEachRebuildVersion(
    key: ByteArray,
    creation: ULong,
    extra: ULong?,
    checkActive: () -> Unit = {},
    validate: ((ULong?) -> Unit)? = null,
    pageSize: Int = 4096,
    visit: (ULong) -> Unit,
) {
    require(pageSize > 0)
    var lower = creation
    var first = true
    while (true) {
        val versions = mutableSetOf<ULong>()
        var upper = ULong.MAX_VALUE
        var more = false
        fun offer(version: ULong) {
            if (version < lower) return
            if (version > upper) {
                more = true
                return
            }
            versions.add(version)
            if (versions.size / 2 >= pageSize) {
                upper = versions.sorted()[pageSize - 1]
                versions.removeAll { it > upper }
                more = true
            }
        }
        offer(creation)
        extra?.let(::offer)
        seek(key)
        if (isValid() && key().contentEquals(key)) next()
        while (isValid()) {
            checkActive()
            val cell = key()
            if (!cell.matchesRangePart(0, key)) break
            if (cell.size <= key.size + VERSION_BYTE_SIZE) {
                if (first) validate?.invoke(null)
                next()
                continue
            }
            val offset = cell.size - VERSION_BYTE_SIZE
            if (first) {
                val version = cell.readReversedVersionBytes(offset)
                validate?.invoke(version)
                offer(version)
                next()
                continue
            }

            // Seek the oldest remaining cell, then walk toward newer versions.
            val qualifier = cell.copyOf(offset)
            seekForPrev(qualifier + lower.toReversedVersionBytes())
            while (isValid()) {
                checkActive()
                val row = key()
                if (row.size != cell.size || !row.matchesRangePart(0, qualifier)) break
                val version = row.readReversedVersionBytes(offset)
                offer(version)
                if (version > upper) break
                prev()
            }
            // Zero is a valid suffix boundary, including an actual version zero.
            val end = qualifier + 0uL.toReversedVersionBytes()
            seek(end)
            if (isValid() && key().contentEquals(end)) next()
        }
        val ordered = versions.sorted()
        // Trimming only discards versions strictly above the retained upper bound.
        // Every remaining version is part of the complete prefix, including the
        // tail accumulated since the last trim. Do not fetch that tail again.
        for (version in ordered) visit(version)
        if (!more) return
        lower = ordered.last() + 1uL
        first = false
    }
}
