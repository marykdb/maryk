package maryk.datastore.shared.encryption

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.arc4random_buf

@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
internal actual suspend fun secureRandomBytes(size: Int, providerBytes: suspend () -> ByteArray): ByteArray =
    ByteArray(size).also { bytes ->
        if (bytes.isNotEmpty()) {
            // The array size fits both the 32-bit and 64-bit Android size_t.
            bytes.usePinned { arc4random_buf(it.addressOf(0), size.convert()) }
        }
    }
