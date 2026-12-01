package maryk.datastore.shared

import maryk.core.models.IsObjectDataModel
import maryk.core.models.SimpleObjectModel
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt64
import maryk.core.values.SimpleObjectValues
import maryk.lib.exceptions.ParseException

private val ReceiptMagic = byteArrayOf(0x4d, 0x4b, 0x54, 0x52, 0x43)
internal const val ReleasedReceiptVersion = 1
internal const val CurrentReceiptVersion = 2

/** The opening upgrade knows these opaque bytes were written with the released request codec. */
fun tagReleasedTransactionReceipt(bytes: ByteArray): ByteArray =
    ReceiptMagic + byteArrayOf(ReleasedReceiptVersion.toByte()) + bytes

internal fun tagCurrentTransactionReceipt(bytes: ByteArray): ByteArray =
    ReceiptMagic + byteArrayOf(CurrentReceiptVersion.toByte()) + bytes

internal fun transactionReceiptVersion(bytes: ByteArray): Int? =
    if (bytes.size > ReceiptMagic.size && ReceiptMagic.indices.all { bytes[it] == ReceiptMagic[it] }) {
        bytes[ReceiptMagic.size].toInt() and 255
    } else null

internal val TransactionReceiptHeaderSize get() = ReceiptMagic.size + 1

/** Reads the committed clock without decoding model-dependent transaction members. */
fun readCommittedTransactionReceiptVersion(bytes: ByteArray): ULong {
    val format = transactionReceiptVersion(bytes)
    if (format != ReleasedReceiptVersion && format != CurrentReceiptVersion) {
        throw ParseException("Unsupported transaction receipt format $format")
    }
    val start = TransactionReceiptHeaderSize + 32 // SHA-256 request fingerprint
    if (bytes.size <= start) throw ParseException("Truncated transaction receipt")
    var offset = start
    return ReceiptVersionProjection.Serializer.readProtoBuf(bytes.size - start, { bytes[offset++] })
        .toDataObject().version ?: throw ParseException("Transaction receipt has no committed version")
}

private data class ReceiptVersionProjection(val version: ULong?) {
    companion object : SimpleObjectModel<ReceiptVersionProjection, IsObjectDataModel<ReceiptVersionProjection>>() {
        val version by number(4u, ReceiptVersionProjection::version, UInt64, required = false)

        override fun invoke(values: SimpleObjectValues<ReceiptVersionProjection>) =
            ReceiptVersionProjection(values(version.index))
    }
}

/** Both encodings are computed before entering backend transaction callbacks. */
data class TransactionFingerprints(
    val current: ByteArray,
    val released: ByteArray?,
    val releasedUnavailableReason: String? = null,
)
