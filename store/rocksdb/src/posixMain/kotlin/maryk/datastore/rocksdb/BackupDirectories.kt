@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package maryk.datastore.rocksdb

import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.F_SETLK
import platform.posix.F_WRLCK
import platform.posix.O_CREAT
import platform.posix.O_RDWR
import platform.posix.SEEK_SET
import platform.posix.close
import platform.posix.closedir
import platform.posix.fcntl
import platform.posix.flock
import platform.posix.lstat
import platform.posix.open
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.rmdir
import platform.posix.free
import platform.posix.mkdir
import platform.posix.realpath
import platform.posix.stat
import platform.posix.unlink

internal actual fun canonicalBackupDirectory(path: String): String = memScoped {
    require(path.isNotBlank() && '\u0000' !in path) { "Invalid backup directory" }
    val resolved = requireNotNull(realpath(path, null)) { "Directory must already exist: $path" }
    val canonical = try { resolved.toKString() } finally { free(resolved) }
    val info = alloc<stat>()
    require(stat(canonical, info.ptr) == 0 && (info.st_mode.toInt() and 0xF000) == 0x4000) {
        "Not a directory: $path"
    }
    canonical
}

internal actual fun tryCreateRocksDirectory(path: String, privateDirectory: Boolean): Boolean =
    mkdir(path, if (privateDirectory) 0x1C0u else 0x1EDu) == 0

internal actual fun removeBackupDirectory(path: String) {
    check(rmdir(path) == 0) { "Cannot remove restore completion guard: $path" }
}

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

internal actual fun backupPathExists(path: String): Boolean = memScoped {
    val info = alloc<stat>()
    lstat(path, info.ptr) == 0
}

internal actual fun lockBackupRepository(directory: String): AutoCloseable {
    val descriptor = open("$directory/.maryk-backup.lock", O_RDWR or O_CREAT, 0x180)
    check(descriptor >= 0) { "Cannot open backup ownership lock: $directory" }
    val acquired = memScoped {
        val lock = alloc<flock>()
        lock.l_type = F_WRLCK.toShort()
        lock.l_whence = SEEK_SET.toShort()
        lock.l_start = 0
        lock.l_len = 0
        fcntl(descriptor, F_SETLK, lock.ptr) == 0
    }
    if (!acquired) {
        close(descriptor)
        error("Backup repository already has an owner: $directory")
    }
    return object : AutoCloseable {
        override fun close() { close(descriptor) }
    }
}

internal actual fun backupDirectorySyncRequired(): Boolean = true

internal actual fun backupOwnershipFileKey(directory: String): String? =
    posixBackupFileIdentity("$directory/.maryk-backup.lock")

// stat layout and dev_t differ between POSIX targets. Keep the FFI field access
// in leaf compilations while exposing only a stable Kotlin type to shared metadata.
internal expect fun posixBackupFileIdentity(path: String): String?
