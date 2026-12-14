package maryk.file

/**
 * Fill the result directly when the size is stable. A file can shrink or grow after opening,
 * so only EOF confirms that a complete read fits. [read] returns zero at EOF, negative on error.
 */
internal inline fun readBoundedBytes(
    size: Long,
    maxBytes: Int,
    read: (buffer: ByteArray, offset: Int, length: Int) -> Int,
): ByteArray? {
    if (size < 0 || size > maxBytes) return null
    var bytes = ByteArray(size.toInt())
    var offset = 0
    val probe = ByteArray(1)
    while (true) {
        while (offset < bytes.size) {
            val count = read(bytes, offset, minOf(bytes.size - offset, 64 * 1024))
            if (count < 0) return null
            if (count == 0) return bytes.copyOf(offset)
            offset += count
        }
        when (read(probe, 0, 1)) {
            0 -> return bytes
            1 -> {
                if (offset == maxBytes) return null
                val capacity = maxOf(8192L, offset * 2L).coerceAtMost(maxBytes.toLong())
                bytes = bytes.copyOf(capacity.toInt())
                bytes[offset++] = probe[0]
            }
            else -> return null
        }
    }
}
