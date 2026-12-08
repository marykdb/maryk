package maryk.datastore.foundationdb.processors.helpers

import maryk.core.properties.references.AnyPropertyReference
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.shared.hasActiveStoredType
import maryk.datastore.shared.storedTypeIndex
import maryk.foundationdb.Transaction

internal fun Transaction.hasActiveStoredType(
    directories: IsTableDirectories,
    key: ByteArray,
    reference: AnyPropertyReference,
    toVersion: ULong?,
    decryptValue: DecryptValue? = null,
): Boolean = hasActiveStoredType(directories, key, 0, key.size, reference, toVersion, decryptValue)

internal fun Transaction.hasActiveStoredType(
    directories: IsTableDirectories,
    key: ByteArray,
    keyOffset: Int,
    keyLength: Int,
    reference: AnyPropertyReference,
    toVersion: ULong?,
    decryptValue: DecryptValue?,
): Boolean = hasActiveStoredType(reference) { parent ->
    val parentBytes = parent.toStorageByteArray()
    val qualifier = ByteArray(keyLength + parentBytes.size)
    key.copyInto(qualifier, 0, keyOffset, keyOffset + keyLength)
    parentBytes.copyInto(qualifier, keyLength)
    getValue(directories, toVersion, qualifier, keyLength = keyLength, decryptValue = decryptValue) { bytes, offset, length ->
        storedTypeIndex(bytes, offset, length)
    }
}
