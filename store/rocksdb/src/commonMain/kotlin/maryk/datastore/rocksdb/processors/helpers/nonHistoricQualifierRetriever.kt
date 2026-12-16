package maryk.datastore.rocksdb.processors.helpers

import maryk.datastore.rocksdb.DBIterator
import maryk.lib.extensions.compare.matchesRangePart

/** Find current qualifiers for [keyBytes], optionally reusing an already positioned entry. */
internal fun DBIterator.nonHistoricQualifierRetriever(
    keyBytes: ByteArray,
    firstQualifier: ByteArray? = null,
    onQualifier: ((ByteArray) -> Unit)? = null,
    onBoundary: ((ByteArray) -> Unit)? = null,
): (((Int) -> Byte, Int) -> Unit) -> Boolean {
    var pending = firstQualifier

    return retrieve@{ resultHandler ->
        val qualifier = pending ?: run {
            next()
            if (!isValid()) return@retrieve false
            key().also {
                if (!it.matchesRangePart(0, keyBytes)) {
                    if (it.size == keyBytes.size) onBoundary?.invoke(it)
                    return@retrieve false
                }
            }
        }
        pending = null
        onQualifier?.invoke(qualifier)
        resultHandler({ qualifier[keyBytes.size + it] }, qualifier.size - keyBytes.size)
        true
    }
}
