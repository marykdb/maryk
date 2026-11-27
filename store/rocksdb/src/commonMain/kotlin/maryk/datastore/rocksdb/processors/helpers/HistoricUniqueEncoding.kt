package maryk.datastore.rocksdb.processors.helpers

import maryk.core.extensions.bytes.invert

internal val HistoricUniqueRelease = byteArrayOf(0)
internal const val HISTORIC_UNIQUE_CLAIM: Byte = 1

internal fun historicUniquePrefix(reference: ByteArray, value: ByteArray): ByteArray {
    val capacity = reference.size.checkedRocksDbByteLengthPlus(value.size)
        .checkedRocksDbByteLengthPlus(reference.count { it == 0.toByte() })
        .checkedRocksDbByteLengthPlus(value.count { it == 0.toByte() })
        .checkedRocksDbByteLengthPlus(4)
    val result = ByteArray(capacity)
    var offset = 0
    fun writeComponent(bytes: ByteArray) {
        for (byte in bytes) {
            result[offset++] = byte
            if (byte == 0.toByte()) result[offset++] = 0xff.toByte()
        }
        offset += 2 // 00 00 terminates the component.
    }
    writeComponent(reference)
    writeComponent(value)
    return result
}

internal fun historicUniqueKey(prefix: ByteArray, version: ByteArray): ByteArray =
    (prefix + version).invert(prefix.size)

internal fun historicUniqueOwner(key: ByteArray): ByteArray = byteArrayOf(HISTORIC_UNIQUE_CLAIM) + key

internal fun ByteArray.isHistoricUniqueOwner(key: ByteArray): Boolean =
    size == key.size + 1 && this[0] == HISTORIC_UNIQUE_CLAIM && key.indices.all { this[it + 1] == key[it] }
