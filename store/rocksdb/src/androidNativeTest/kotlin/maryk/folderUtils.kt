@file:OptIn(ExperimentalForeignApi::class)

package maryk

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.convert
import kotlinx.cinterop.staticCFunction
import platform.posix.FTW_DEPTH
import platform.posix.FTW_PHYS
import platform.posix.S_IRWXU
import platform.posix.closedir
import platform.posix.mkdir
import platform.posix.nftw
import platform.posix.opendir
import platform.posix.remove

@OptIn(UnsafeNumber::class)
actual fun createFolder(path: String): Boolean =
    mkdir(path, S_IRWXU.convert()) == 0

actual fun deleteFolder(path: String): Boolean = nftw(
    path,
    staticCFunction { entry, _, _, _ -> remove(entry) },
    16,
    FTW_DEPTH or FTW_PHYS,
) == 0

actual fun doesFolderExist(path: String): Boolean {
    val directory = opendir(path)
    if (directory != null) {
        closedir(directory)
        return true
    }
    return false
}
