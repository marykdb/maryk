package maryk.datastore.foundationdb.processors.helpers

import maryk.core.extensions.bytes.invert
import maryk.foundationdb.KeyValue
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.async.CloseableAsyncIterator
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories

internal fun writeHistoricTable(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    keyBytes: ByteArray,
    qualifier: ByteArray,
    version: ByteArray,
    value: ByteArray,
) {
    if (tableDirs is HistoricTableDirectories) {
        tr.set(packHistoricTableKey(tableDirs.historicTablePrefix, keyBytes, qualifier, version), value)
    }
}

internal fun writeHistoricUnique(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    keyBytes: ByteArray,
    qualifier: ByteArray,
    version: ByteArray,
) {
    if (tableDirs is HistoricTableDirectories) {
        val encodedQualifier = encodeZeroFreeUsing01(qualifier)
        tr.set(packVersionedKey(tableDirs.historicUniquePrefix, encodedQualifier, version = version), keyBytes)
    }
}

/** An empty owner value ends the active unique interval at this revision. */
internal fun writeHistoricUniqueRelease(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    qualifier: ByteArray,
    version: ByteArray,
) = writeHistoricUnique(tr, tableDirs, byteArrayOf(), qualifier, version)

internal fun writeHistoricIndex(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    indexRefBytes: ByteArray,
    keyAndValue: ByteArray,
    version: ByteArray,
    value: ByteArray,
) {
    if (tableDirs is HistoricTableDirectories) {
        // Encode the full qualifier (indexRef || valueAndKey) directly into the final zero-free buffer.
        val encodedQualifier = encodeZeroFreeUsing01(indexRefBytes, keyAndValue)
        tr.set(packVersionedKey(tableDirs.historicIndexPrefix, encodedQualifier, version = version), value)
    }
}

/** Encode the historic qualifier directly into the final key, preserving the released layout. */
internal fun packHistoricTableKey(
    directory: ByteArray,
    key: ByteArray,
    qualifier: ByteArray,
    version: ByteArray,
): ByteArray {
    val qualifierOffset = directory.size.checkedZeroFreeLengthPlus(key.size)
    val versionOffset = qualifierOffset.checkedZeroFreeLengthPlus(qualifier.zeroFreeEncodedLength())
        .checkedZeroFreeLengthPlus(1)
    return ByteArray(versionOffset.checkedZeroFreeLengthPlus(version.size)).also { packed ->
        directory.copyInto(packed)
        key.copyInto(packed, directory.size)
        encodeZeroFreeUsing01Into(qualifier, 0, qualifier.size, packed, qualifierOffset)
        version.copyInto(packed, versionOffset)
        packed.invert(versionOffset)
    }
}

/** A zero separator isolates this qualifier. Inverted versions put the newest eligible row first. */
internal fun historicQualifierRange(
    encodedPrefix: ByteArray,
    reversedToVersion: ByteArray,
    reversedVersionBeforeFrom: ByteArray? = null,
): Range = Range(
    packKey(encodedPrefix, byteArrayOf(0), reversedToVersion),
    if (reversedVersionBeforeFrom == null) packKey(encodedPrefix, byteArrayOf(1))
    else packKey(encodedPrefix, byteArrayOf(0), reversedVersionBeforeFrom),
)

internal inline fun Transaction.firstHistoricEntry(
    encodedPrefix: ByteArray,
    toVersion: ULong,
    accept: (KeyValue) -> Boolean = { true },
): KeyValue? {
    val range = historicQualifierRange(encodedPrefix, toVersion.toReversedVersionBytes())
    val iterator = getRange(range).iterator()
    try {
        while (iterator.hasNext()) {
            val entry = iterator.nextBlocking()
            if (entry.key.size == encodedPrefix.size + 1 + VERSION_BYTE_SIZE && accept(entry)) return entry
        }
        return null
    } finally {
        if (iterator is CloseableAsyncIterator<KeyValue>) iterator.close() else iterator.cancel()
    }
}
