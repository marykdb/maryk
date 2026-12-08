@file:OptIn(ExperimentalForeignApi::class)

package maryk.datastore.rocksdb

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.rmdir
import platform.posix.stat
import platform.posix.unlink

internal actual fun posixBackupFileIdentity(path: String): String? = memScoped {
    val info = alloc<stat>()
    if (stat(path, info.ptr) != 0) null else "${info.st_dev}:${info.st_ino}"
}

// POSIX directory APIs expose platform-specific directory handle and entry types.
internal actual fun removeBackupVerificationDirectory(path: String) {
    val directory = checkNotNull(opendir(path)) { "Cannot list backup verification directory: $path" }
    try {
        while (true) {
            val entry = readdir(directory)?.pointed?.d_name?.toKString() ?: break
            if (entry == "." || entry == "..") continue
            check(unlink("$path/$entry") == 0) { "Cannot remove backup verification file: $path/$entry" }
        }
    } finally {
        closedir(directory)
    }
    check(rmdir(path) == 0) { "Cannot remove backup verification directory: $path" }
}
