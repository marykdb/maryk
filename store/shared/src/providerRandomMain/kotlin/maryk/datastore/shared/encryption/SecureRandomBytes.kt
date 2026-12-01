package maryk.datastore.shared.encryption

internal actual suspend fun secureRandomBytes(size: Int, providerBytes: suspend () -> ByteArray): ByteArray =
    providerBytes()
