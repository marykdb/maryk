package maryk.datastore.rocksdb

import maryk.rocksdb.ColumnFamilyHandle
import maryk.rocksdb.ReadOptions
import maryk.rocksdb.Slice
import maryk.rocksdb.copyPortableOptions

/** Derives bounds from an unbounded [source], which retains ownership of its snapshot. */
internal inline fun <T> DBAccessor.withBoundedIterator(
    source: ReadOptions,
    family: ColumnFamilyHandle,
    lower: ByteArray?,
    upper: ByteArray?,
    block: (DBIterator) -> T,
): T = lower?.let(::Slice).use { lowerSlice ->
    upper?.let(::Slice).use { upperSlice ->
        source.copyPortableOptions().use { options ->
            options.setPrefixSameAsStart(false)
                .setAutoPrefixMode(false)
                .setTotalOrderSeek(true)
            lowerSlice?.let { options.setIterateLowerBound(it) }
            upperSlice?.let { options.setIterateUpperBound(it) }
            getIterator(options, family).use(block)
        }
    }
}

/** Unsigned bytewise prefix successor. All-FF and empty prefixes have no finite upper bound. */
internal fun bytewisePrefixLimit(prefix: ByteArray): ByteArray? {
    for (index in prefix.lastIndex downTo 0) {
        val value = prefix[index].toInt() and 0xff
        if (value != 0xff) return prefix.copyOf(index + 1).also { it[index] = (value + 1).toByte() }
    }
    return null
}
