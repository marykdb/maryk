package maryk.datastore.rocksdb.processors.helpers

import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.processors.SOFT_DELETE_INDICATOR
import maryk.lib.extensions.compare.compareToRange
import maryk.lib.extensions.compare.matchesRange
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ReadOptions

internal class HistoricalTableReader(
    dbAccessor: DBAccessor,
    columnFamilies: HistoricTableColumnFamilies,
    readOptions: ReadOptions,
    toVersion: ULong,
) : AutoCloseable {
    val iterator: DBIterator = dbAccessor.getIterator(readOptions, columnFamilies.historic.table)
    private val versionBytes = toVersion.toReversedVersionBytes()

    fun seekRecordMarker(key: ByteArray): Boolean {
        iterator.seek(key)
        return iterator.isValid() && iterator.key().contentEquals(key)
    }

    /** Positions the cursor at the first qualifier when the creation marker and qualifier order prove no deletion is archived. */
    fun firstQualifierWithoutDeleteMarker(key: ByteArray, atRecordMarker: Boolean = false): ByteArray? =
        iterator.firstHistoricQualifierWithoutDeleteMarker(key, atRecordMarker || seekRecordMarker(key))

    fun currentQualifierWithoutDeleteMarker(key: ByteArray): ByteArray? =
        iterator.currentHistoricQualifierWithoutDeleteMarker(key)

    fun <T : Any> getValue(
        keyAndReference: ByteArray,
        handleResult: (ByteArray, Int, Int) -> T?
    ): T? = iterator.readHistoricalValue(keyAndReference, versionBytes, skipPropertyDeleteMarkers = true) { result, _, _ ->
        handleResult(result, 0, result.size)
    }

    fun <T : Any> getVersionedMetadata(
        keyAndReference: ByteArray,
        handleResult: (ByteArray, ULong) -> T?
    ): T? = iterator.readHistoricalValue(keyAndReference, versionBytes, skipPropertyDeleteMarkers = false) { result, key, versionOffset ->
        handleResult(result, key.readReversedVersionBytes(versionOffset))
    }

    fun <R : Any> iterateValues(
        keyLength: Int,
        reference: ByteArray,
        handleValue: (ByteArray, Int, Int, ByteArray, Int, Int) -> R?
    ): R? {
        val toSeek = reference + versionBytes
        iterator.seek(toSeek)
        var lastReferenceBytes: ByteArray? = null
        var lastReferenceLength = 0
        while (iterator.isValid()) {
            val referenceBytes = iterator.key()
            if (!referenceBytes.matchesRangePart(0, reference)) {
                break
            }
            val versionOffset = referenceBytes.size - versionBytes.size
            if (versionOffset < reference.size) {
                iterator.next()
                continue
            }
            if (versionBytes.compareToRange(referenceBytes, versionOffset) <= 0) {
                val previousReferenceBytes = lastReferenceBytes
                if (
                    previousReferenceBytes != null &&
                    lastReferenceLength == versionOffset &&
                    referenceBytes.matchesRange(0, previousReferenceBytes, versionOffset, 0, lastReferenceLength)
                ) {
                    iterator.next()
                    continue
                }
                lastReferenceBytes = referenceBytes.copyOf()
                lastReferenceLength = versionOffset

                val value = iterator.value()
                if (value.isHistoricDeleteMarker()) {
                    iterator.next()
                    continue
                }
                handleValue(referenceBytes, keyLength, versionOffset - keyLength, value, 0, value.size)?.let { return it }
            }
            iterator.next()
        }
        return null
    }

    override fun close() {
        iterator.close()
    }

}

internal fun <T : Any> DBIterator.readHistoricalMetadata(
    qualifier: ByteArray,
    cutoff: ULong,
    handleResult: (ByteArray, ULong) -> T?,
): T? = readHistoricalValue(qualifier, cutoff.toReversedVersionBytes(), skipPropertyDeleteMarkers = false) { bytes, key, offset ->
    handleResult(bytes, key.readReversedVersionBytes(offset))
}

private inline fun <T : Any> DBIterator.readHistoricalValue(
    qualifier: ByteArray,
    versionBytes: ByteArray,
    skipPropertyDeleteMarkers: Boolean,
    handleResult: (ByteArray, ByteArray, Int) -> T?,
): T? {
    seek(qualifier + versionBytes)
    while (isValid()) {
        val key = key()
        if (!key.matchesRangePart(0, qualifier)) break
        val versionOffset = key.size - versionBytes.size
        if (versionOffset == qualifier.size && versionBytes.compareToRange(key, versionOffset) <= 0) {
            val result = value()
            if (skipPropertyDeleteMarkers && result.isHistoricDeleteMarker()) return null
            return handleResult(result, key, versionOffset)
        }
        next()
    }
    return null
}

internal fun DBIterator.firstHistoricQualifierWithoutDeleteMarker(key: ByteArray, atRecordMarker: Boolean): ByteArray? {
    if (!atRecordMarker) return null
    next()
    return currentHistoricQualifierWithoutDeleteMarker(key)
}

private fun DBIterator.currentHistoricQualifierWithoutDeleteMarker(key: ByteArray): ByteArray? {
    if (!isValid()) return null
    return key().takeIf {
        it.size > key.size + VERSION_BYTE_SIZE &&
            it.matchesRangePart(0, key) &&
            it[key.size] != SOFT_DELETE_INDICATOR
    }
}
