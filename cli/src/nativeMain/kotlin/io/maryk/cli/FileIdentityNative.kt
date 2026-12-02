@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package io.maryk.cli

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.stat

internal actual fun sameFilesystemEntry(first: String, second: String): Boolean {
    if ('\u0000' in first || '\u0000' in second) return false
    return memScoped {
        val firstEntry = alloc<stat>()
        val secondEntry = alloc<stat>()
        stat(first, firstEntry.ptr) == 0 &&
            stat(second, secondEntry.ptr) == 0 &&
            firstEntry.st_dev == secondEntry.st_dev &&
            firstEntry.st_ino == secondEntry.st_ino
    }
}
