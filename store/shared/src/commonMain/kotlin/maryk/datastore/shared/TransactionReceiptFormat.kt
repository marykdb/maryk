package maryk.datastore.shared

import maryk.core.models.IsObjectDataModel
import maryk.core.models.SimpleObjectModel
import maryk.core.properties.definitions.number
import maryk.core.properties.types.numeric.UInt64
import maryk.core.values.SimpleObjectValues
import maryk.lib.exceptions.ParseException
import maryk.core.exceptions.RequestException
import maryk.datastore.shared.encryption.ContextualFieldEncryptionProvider
import maryk.datastore.shared.encryption.FieldEncryptionContext
import maryk.datastore.shared.encryption.FieldEncryptionProvider

private val ReceiptMagic = byteArrayOf(0x4d, 0x4b, 0x54, 0x52, 0x43)
internal const val ReleasedReceiptVersion = 1
internal const val CurrentReceiptVersion = 2
private const val ProtectedReceiptVersion = 3
internal const val CompactReceiptVersion = 4
private const val ProtectedReceiptClockSize = 8

/** The opening upgrade knows these opaque bytes were written with the released request codec. */
fun tagReleasedTransactionReceipt(bytes: ByteArray): ByteArray =
    ReceiptMagic + byteArrayOf(ReleasedReceiptVersion.toByte()) + bytes

internal fun tagCurrentTransactionReceipt(bytes: ByteArray): ByteArray =
    ReceiptMagic + byteArrayOf(CurrentReceiptVersion.toByte()) + bytes

internal fun tagCompactReceipt(bytes: ByteArray): ByteArray =
    ReceiptMagic + byteArrayOf(CompactReceiptVersion.toByte()) + bytes

internal fun transactionReceiptVersion(bytes: ByteArray): Int? =
    if (bytes.size > ReceiptMagic.size && ReceiptMagic.indices.all { bytes[it] == ReceiptMagic[it] }) {
        bytes[ReceiptMagic.size].toInt() and 255
    } else null

internal val TransactionReceiptHeaderSize get() = ReceiptMagic.size + 1

fun isProtectedTransactionReceipt(bytes: ByteArray): Boolean =
    transactionReceiptVersion(bytes) == ProtectedReceiptVersion

private fun protectedReceiptContext(transactionId: String, clock: ByteArray) =
    FieldEncryptionContext(0u, transactionId.encodeToByteArray(), byteArrayOf(7, 1) + clock)

/** Preserve the full or compact payload inside a context-bound encrypted v3 envelope. */
suspend fun protectTransactionReceipt(
    receipt: ByteArray,
    transactionId: String,
    committedVersion: ULong,
    provider: FieldEncryptionProvider?,
    required: Boolean,
): ByteArray {
    if (!required) return receipt
    val contextual = provider as? ContextualFieldEncryptionProvider
        ?: throw RequestException("Sensitive model transactions require contextual receipt encryption")
    val clock = ByteArray(ProtectedReceiptClockSize) { index -> (committedVersion shr (56 - index * 8)).toByte() }
    return ReceiptMagic + byteArrayOf(ProtectedReceiptVersion.toByte()) + clock +
        contextual.encrypt(protectedReceiptContext(transactionId, clock), receipt)
}

suspend fun openTransactionReceipt(
    receipt: ByteArray,
    transactionId: String,
    provider: FieldEncryptionProvider?,
    rawFingerprint: ByteArray? = null,
): ByteArray {
    if (rawFingerprint != null && receipt.size >= rawFingerprint.size &&
        rawFingerprint.indices.all { receipt[it] == rawFingerprint[it] }) return receipt
    if (!isProtectedTransactionReceipt(receipt)) return receipt
    val start = TransactionReceiptHeaderSize
    if (receipt.size <= start + ProtectedReceiptClockSize) throw ParseException("Truncated protected transaction receipt")
    val contextual = provider as? ContextualFieldEncryptionProvider
        ?: throw RequestException("Protected transaction receipt requires contextual field encryption")
    val clock = receipt.copyOfRange(start, start + ProtectedReceiptClockSize)
    val plain = contextual.decrypt(
        protectedReceiptContext(transactionId, clock), receipt,
        start + ProtectedReceiptClockSize, receipt.size - start - ProtectedReceiptClockSize,
    )
    val format = transactionReceiptVersion(plain)
    if ((format != CurrentReceiptVersion && format != CompactReceiptVersion) ||
        readCommittedTransactionReceiptVersion(plain) != clock.fold(0uL) { value, byte ->
            (value shl 8) or byte.toUByte().toULong()
        }
    ) throw ParseException("Protected transaction receipt has a mismatched committed version")
    return plain
}

/** Reads the committed clock without decoding model-dependent transaction members. */
fun readCommittedTransactionReceiptVersion(bytes: ByteArray): ULong {
    val format = transactionReceiptVersion(bytes)
    if (format == ProtectedReceiptVersion) {
        if (bytes.size <= TransactionReceiptHeaderSize + ProtectedReceiptClockSize) {
            throw ParseException("Truncated protected transaction receipt")
        }
        return (TransactionReceiptHeaderSize until TransactionReceiptHeaderSize + ProtectedReceiptClockSize)
            .fold(0uL) { value, index -> (value shl 8) or bytes[index].toUByte().toULong() }
    }
    if (format != ReleasedReceiptVersion && format != CurrentReceiptVersion && format != CompactReceiptVersion) {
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
