package maryk.datastore.remote

import maryk.core.exceptions.RequestAdmissionException
import maryk.core.models.serializers.IsObjectDataModelSerializer
import maryk.core.models.IsObjectDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.protobuf.WriteCache
import maryk.core.values.ObjectValues
import maryk.datastore.shared.rethrowIfFatal

internal object RemoteStoreCodec {
    fun <DO : Any, CX : IsPropertyContext> encode(
        serializer: IsObjectDataModelSerializer<DO, *, CX, CX>,
        value: DO,
        context: CX?,
        maxBytes: Int? = null,
    ): ByteArray {
        val cache = WriteCache()
        val length = serializer.calculateObjectProtoBufLength(value, cache, context)
        if (length < 0) {
            throw IllegalStateException("Proto payload length is negative: $length")
        }
        if (maxBytes != null && length > maxBytes) {
            throw RemotePayloadLimitExceeded(length, maxBytes)
        }
        val bytes = ByteArray(length)
        var index = 0
        serializer.writeObjectProtoBuf(value, cache, { byte ->
            if (index >= bytes.size) {
                throw IllegalStateException("Proto length mismatch: attempted to write past ${bytes.size} bytes.")
            }
            bytes[index++] = byte
        }, context)
        check(index == bytes.size) { "Proto length mismatch: wrote $index of ${bytes.size} bytes." }
        return bytes
    }

    fun <DO : Any, DM : IsObjectDataModel<DO>, CX : IsPropertyContext> encodeValues(
        serializer: IsObjectDataModelSerializer<DO, DM, CX, CX>,
        values: ObjectValues<DO, DM>,
        context: CX?,
        maxBytes: Int? = null,
    ): ByteArray {
        val cache = WriteCache()
        val length = serializer.calculateProtoBufLength(values, cache, context)
        if (length < 0) {
            throw IllegalStateException("Proto payload length is negative: $length")
        }
        if (maxBytes != null && length > maxBytes) {
            throw IllegalStateException("Proto payload exceeds max size: $length > $maxBytes")
        }
        val bytes = ByteArray(length)
        var index = 0
        serializer.writeProtoBuf(values, cache, { byte ->
            if (index >= bytes.size) {
                throw IllegalStateException(
                    "Proto length mismatch: attempted to write past ${bytes.size} bytes."
                )
            }
            bytes[index++] = byte
        }, context)
        check(index == bytes.size) { "Proto length mismatch: wrote $index of ${bytes.size} bytes." }
        return bytes
    }

    fun <DO : Any, CX : IsPropertyContext> decode(
        serializer: IsObjectDataModelSerializer<DO, *, CX, CX>,
        bytes: ByteArray,
        context: CX?,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): DO {
        val values = decodeValues(serializer, bytes, context, offset, length)
        return try {
            values.toDataObject()
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            if (error is RequestAdmissionException) throw error
            throw IllegalStateException("Invalid proto payload or trailing bytes", error)
        }
    }

    fun <DO : Any, DM : IsObjectDataModel<DO>, CX : IsPropertyContext> decodeValues(
        serializer: IsObjectDataModelSerializer<DO, DM, CX, CX>,
        bytes: ByteArray,
        context: CX?,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): ObjectValues<DO, DM> {
        require(offset >= 0 && offset <= bytes.size && length >= 0 && length <= bytes.size - offset) {
            "Invalid proto payload range: offset=$offset length=$length size=${bytes.size}"
        }
        val endIndex = offset + length
        var index = offset
        // The array bound already isolates the last frame and ordinary unframed payloads.
        val reader: () -> Byte = if (endIndex == bytes.size) {
            { bytes[index++] }
        } else {
            {
                check(index < endIndex) { "Proto payload truncated" }
                bytes[index++]
            }
        }
        val values = try {
            serializer.readProtoBuf(length, reader, context)
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            if (error is RequestAdmissionException) throw error
            throw IllegalStateException("Invalid proto payload or trailing bytes", error)
        }
        if (index != endIndex) {
            throw IllegalStateException("Proto payload has trailing bytes: consumed=${index - offset} total=$length")
        }
        return values
    }

    fun lengthPrefix(length: Int): ByteArray {
        require(length >= 0) { "Length prefix cannot encode negative lengths." }
        val bytes = ByteArray(4)
        bytes[0] = ((length ushr 24) and 0xFF).toByte()
        bytes[1] = ((length ushr 16) and 0xFF).toByte()
        bytes[2] = ((length ushr 8) and 0xFF).toByte()
        bytes[3] = (length and 0xFF).toByte()
        return bytes
    }

    fun readLengthPrefix(bytes: ByteArray, offset: Int): LengthResult? {
        if (offset < 0) return null
        if (offset > bytes.size - 4) return null
        val length = ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
        return LengthResult(length, offset + 4)
    }

    fun encodeVersion(version: ULong): ByteArray = ByteArray(ULong.SIZE_BYTES).also { bytes ->
        repeat(ULong.SIZE_BYTES) { index ->
            bytes[index] = (version shr (56 - index * 8)).toByte()
        }
    }

    fun decodeVersion(bytes: ByteArray): ULong {
        require(bytes.size == ULong.SIZE_BYTES) {
            "Version payload must contain exactly ${ULong.SIZE_BYTES} bytes"
        }
        var version = 0uL
        bytes.forEach { byte ->
            version = (version shl 8) or byte.toUByte().toULong()
        }
        return version
    }

    data class LengthResult(val length: Int, val nextOffset: Int)
}

internal class RemotePayloadLimitExceeded(length: Int, limit: Int) :
    IllegalStateException("Proto payload exceeds max size: $length > $limit")
