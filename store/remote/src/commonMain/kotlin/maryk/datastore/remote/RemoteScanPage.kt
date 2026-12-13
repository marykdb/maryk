package maryk.datastore.remote

import maryk.core.properties.types.Bytes
import maryk.core.query.requests.IndexScanWindow
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.ValuesResponse
import maryk.datastore.shared.ScanPageCapture

/** One normal length-prefixed response followed by the window flag and length-prefixed tuples. */
internal fun ScanPageCapture.appendTo(frame: ByteArray, response: ValuesResponse<*>): ByteArray {
    finish(response)
    val opening = window
    val length = orderKeys.sumOf { it.size + Int.SIZE_BYTES } + (opening?.let { it.orderKey.size + Int.SIZE_BYTES } ?: 0)
    check(length <= maxBytes)
    val result = frame.copyOf(frame.size + 1 + length)
    var offset = frame.size
    result[offset++] = when {
        opening == null -> 0
        opening.includeStart -> 1
        else -> 2
    }
    fun write(bytes: Bytes) {
        RemoteStoreCodec.lengthPrefix(bytes.size).copyInto(result, offset)
        offset += Int.SIZE_BYTES
        bytes.bytes.copyInto(result, offset)
        offset += bytes.size
    }
    opening?.let { write(it.orderKey) }
    orderKeys.forEach(::write)
    return result
}

internal fun ScanPageCapture.readFrom(bytes: ByteArray, start: Int, response: ValuesResponse<*>) {
    reset()
    check(start in 0 until bytes.size && bytes.size - start - 1 <= maxBytes) { "Invalid scan metadata length" }
    var offset = start
    fun read(): ByteArray {
        val size = checkNotNull(RemoteStoreCodec.readLengthPrefix(bytes, offset)) { "Missing scan tuple size" }
        check(size.length in 1..(bytes.size - size.nextOffset)) { "Invalid scan tuple size" }
        offset = size.nextOffset + size.length
        return bytes.copyOfRange(size.nextOffset, offset)
    }
    val flag = bytes[offset++].toInt()
    val index = response.dataFetchType as? FetchByIndexScan
    check(flag == 0 || flag in 1..2 && index != null) { "Invalid scan window flag" }
    if (flag != 0) {
        val opening = read()
        check(opening.size >= response.dataModel.Meta.keyByteSize) { "Invalid scan window tuple" }
        checkNotNull(index).withOpeningIndexWindow(IndexScanWindow(Bytes(opening), flag == 1))
    }
    if (index != null) for (value in response.values) {
        val tuple = read()
        val key = value.key
        val keyOffset = tuple.size - key.size
        check(keyOffset >= 0 && (0 until key.size).all { tuple[keyOffset + it] == key[it] }) {
            "Ordering tuple does not match the scan row"
        }
        emitted(tuple)
    }
    check(offset == bytes.size) { "Unexpected trailing scan metadata" }
    finish(response)
}
