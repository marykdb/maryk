package io.maryk.cli

internal expect fun readStdinBytes(maxBytes: Int = MAX_STDIN_BYTES): ByteArray

internal const val MAX_STDIN_BYTES = 64 * 1024 * 1024
internal const val INTERACTIVE_RECORD_STDIN_ERROR =
    "Use a file in the interactive CLI, or pipe standard input to `maryk --exec`."

/** A negative read means EOF. A zero read (including EINTR) retries in place. */
internal inline fun readBoundedInput(maxBytes: Int, read: (ByteArray, Int, Int) -> Int): ByteArray {
    require(maxBytes >= 0)
    var chunk = ByteArray(minOf(4096, maxBytes))
    var used = 0
    var total = 0
    val full = mutableListOf<ByteArray>()
    val probe = ByteArray(1)
    while (true) {
        if (used == chunk.size) {
            // Check EOF before growing, including when input exactly fills the limit.
            val next = read(probe, 0, 1)
            if (next < 0) break
            if (next == 0) continue
            require(total < maxBytes) { "stdin payload exceeds max size: $maxBytes bytes" }
            full.add(chunk)
            chunk = ByteArray(minOf(maxBytes - total, chunk.size * 2, 65536))
            chunk[0] = probe[0]
            used = 1
            total++
        } else {
            val count = read(chunk, used, chunk.size - used)
            if (count < 0) break
            used += count
            total += count
        }
    }
    if (full.isEmpty()) return if (used == chunk.size) chunk else chunk.copyOf(used)

    val result = ByteArray(total)
    var offset = 0
    for (segment in full) {
        segment.copyInto(result, offset)
        offset += segment.size
    }
    return chunk.copyInto(result, offset, endIndex = used)
}
