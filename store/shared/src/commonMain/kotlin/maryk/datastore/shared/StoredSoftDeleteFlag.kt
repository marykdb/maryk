package maryk.datastore.shared

import maryk.core.exceptions.StorageException

internal class InvalidSoftDeleteFlag(value: Byte) :
    StorageException("Invalid stored soft-delete flag: ${value.toUByte()}")

/** The flag controls record visibility. An unknown value cannot be treated as an undelete. */
fun decodeStoredSoftDeleteFlag(value: Byte): Boolean = when (value) {
    0.toByte() -> false
    1.toByte() -> true
    else -> throw InvalidSoftDeleteFlag(value)
}
