package maryk.datastore.shared

import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Bytes

/**
 * A missing directory entry establishes absence only if no primary data survives for that key.
 * Only probe the primary tables on a directory miss. Backends can use reads already made in the same transaction.
 */
inline fun checkRecordDirectory(
    key: ByteArray,
    directoryPresent: Boolean,
    hasPrimaryRows: () -> Boolean,
    onConflict: (String) -> Nothing = { throw StorageException(it) },
) {
    if (!directoryPresent && hasPrimaryRows()) {
        onConflict("Primary rows remain without a current directory entry for ${Bytes(key)}")
    }
}
