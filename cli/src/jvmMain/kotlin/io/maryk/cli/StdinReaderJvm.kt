package io.maryk.cli

import java.io.ByteArrayOutputStream

internal actual fun readStdinBytes(maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        val readCount = System.`in`.read(buffer)
        if (readCount < 0) break
        if (readCount == 0) continue
        if (readCount > maxBytes - output.size()) {
            throw IllegalArgumentException("stdin payload exceeds max size: $maxBytes bytes")
        }
        output.write(buffer, 0, readCount)
    }
    return output.toByteArray()
}
