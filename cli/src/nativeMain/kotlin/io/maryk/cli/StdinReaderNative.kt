@file:OptIn(ExperimentalForeignApi::class)

package io.maryk.cli

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.STDIN_FILENO
import platform.posix.errno
import platform.posix.read
import platform.posix.strerror

internal actual fun readStdinBytes(maxBytes: Int): ByteArray =
    readBoundedInput(maxBytes) { buffer, offset, count ->
        val readCount = buffer.usePinned { pinned ->
            read(STDIN_FILENO, pinned.addressOf(offset), count.toULong())
        }.toInt()
        when {
            readCount < 0 && errno == EINTR -> 0
            readCount < 0 -> throw IllegalStateException("Could not read stdin: ${errnoMessage()}")
            readCount == 0 -> -1
            else -> readCount
        }
    }

private fun errnoMessage(): String = strerror(errno)?.toKString() ?: "errno $errno"
