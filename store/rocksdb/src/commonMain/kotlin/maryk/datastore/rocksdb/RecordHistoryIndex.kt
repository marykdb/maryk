package maryk.datastore.rocksdb

import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes

private val recordHistoryIndexPrefix = "maryk.history/by-record-v1/".encodeToByteArray()

internal fun recordHistoryPrefix(key: ByteArray): ByteArray = recordHistoryIndexPrefix + key

internal fun recordHistoryKey(key: ByteArray, backwardsVersion: ByteArray): ByteArray =
    recordHistoryPrefix(key) + backwardsVersion

internal fun TableColumnFamilies.recordHistoryKey(versionFirstKey: ByteArray): ByteArray =
    recordHistoryKey(
        versionFirstKey.copyOfRange(ULong.SIZE_BYTES, ULong.SIZE_BYTES + keyByteSize),
        versionFirstKey.copyOfRange(0, ULong.SIZE_BYTES),
    )

internal fun Transaction.writeRecordHistory(
    families: TableColumnFamilies,
    version: ULong,
    key: ByteArray,
    marker: ByteArray,
) {
    val history = families.updateHistory ?: return
    val backwardsVersion = version.toReversedVersionBytes()
    put(history, backwardsVersion + key, marker)
    put(families.model, recordHistoryKey(key, backwardsVersion), byteArrayOf())
}
