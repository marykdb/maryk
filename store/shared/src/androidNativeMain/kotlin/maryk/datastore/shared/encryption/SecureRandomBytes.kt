package maryk.datastore.shared.encryption

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.arc4random_buf

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun secureRandomBytes(size: Int, providerBytes: suspend () -> ByteArray): ByteArray =
    ByteArray(size).also { bytes ->
        if (bytes.isNotEmpty()) {
            bytes.usePinned { arc4random_buf(it.addressOf(0), size.convert()) }
        }
    }
