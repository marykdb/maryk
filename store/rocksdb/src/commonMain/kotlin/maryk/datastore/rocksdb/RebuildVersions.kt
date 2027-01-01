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
    // Flip the sign bit so the signed primitive sort has unsigned timestamp order.
    val limit = if (pageSize > Int.MAX_VALUE / 2) Int.MAX_VALUE else pageSize * 2
    var buffer = LongArray(minOf(32, limit))
    val reuseKeys = this::class == DBIterator::class
    var lower = creation
    var first = true
    while (true) {
        var count = 0
        var upper = ULong.MAX_VALUE
        var more = false
        fun sortDistinct() {
            if (count < 2) return
            buffer.sort(0, count)
            var write = 1
            for (read in 1 until count) {
                val value = buffer[read]
                if (value != buffer[write - 1]) buffer[write++] = value
            }
            count = write
        }
        fun offer(version: ULong) {
            if (version < lower) return
            if (version > upper) {
                more = true
                return
            }
            if (count == buffer.size) buffer = buffer.copyOf(count + minOf(count, limit - count))
            buffer[count++] = version.toLong() xor Long.MIN_VALUE
            if (count == limit) {
                sortDistinct()
                if (count > pageSize) {
                    count = pageSize
                    upper = (buffer[count - 1] xor Long.MIN_VALUE).toULong()
                    more = true
                }
            }
        }
        offer(creation)
        extra?.let(::offer)
        seek(key)
        if (isValid() && key().contentEquals(key)) next()
        // A transaction iterator may charge each read against a byte budget.
        // Leave those iterators on the one-read path even for unusually long keys.
        val reusable = first && reuseKeys
        var scratch = if (reusable) ByteArray(key.size + VERSION_BYTE_SIZE + 32) else null
        while (isValid()) {
            checkActive()
            val target = scratch
            val cell: ByteArray
            val cellSize: Int
            if (target == null) {
                cell = key()
                cellSize = cell.size
            } else {
                cellSize = readKey(target)
                if (cellSize <= target.size) cell = target
                else {
                    cell = key()
                    scratch = cell
                }
            }
            if (cellSize < key.size || !cell.matchesRangePart(0, key)) break
            if (cellSize <= key.size + VERSION_BYTE_SIZE) {
                if (first) validate?.invoke(null)
                next()
                continue
            }
            val offset = cellSize - VERSION_BYTE_SIZE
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
                val row = if (reuseKeys) {
                    if (readKey(cell) != cell.size) break
                    cell
                } else key()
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
        // Every removed revision was strictly above the retained prefix. Publish
        // that entire prefix only after the first pass has validated every cell.
        sortDistinct()
        for (i in 0 until count) visit((buffer[i] xor Long.MIN_VALUE).toULong())
        if (!more) return
        lower = (buffer[count - 1] xor Long.MIN_VALUE).toULong() + 1uL
        first = false
    }
}
