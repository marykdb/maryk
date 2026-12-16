package maryk.datastore.rocksdb.processors.helpers

import maryk.core.exceptions.StorageException
import maryk.core.properties.types.Key
import maryk.datastore.rocksdb.DBIterator
import maryk.lib.extensions.compare.compareTo

/** Check existence of the [key] on [iterator] by checking existence of creation time */
internal fun checkExistence(
    iterator: DBIterator,
    key: Key<*>,
) = checkExistence(iterator, key.bytes)

internal fun checkExistence(
    iterator: DBIterator,
    keyBytes: ByteArray,
) {
    if (iterator.isValid()) {
        var currentKey = iterator.key()
        when {
            keyBytes.contentEquals(currentKey) -> return
            keyBytes compareTo currentKey < 0 -> {
                iterator.seek(keyBytes)
                if (iterator.isValid() && keyBytes.contentEquals(iterator.key())) {
                    return
                }
                throw StorageException("Key does not exist while it should have existed")
            }
            else -> {
                repeat(MAX_LINEAR_ADVANCE_STEPS) {
                    iterator.next()
                    if (!iterator.isValid()) {
                        throw StorageException("Key does not exist while it should have existed")
                    }
                    currentKey = iterator.key()
                    when {
                        keyBytes.contentEquals(currentKey) -> return
                        keyBytes compareTo currentKey < 0 ->
                            throw StorageException("Key does not exist while it should have existed")
                    }
                }
            }
        }
    }

    iterator.seek(keyBytes)
    if (!iterator.isValid() || !keyBytes.contentEquals(iterator.key())) {
        throw StorageException("Key does not exist while it should have existed")
    }
}

private const val MAX_LINEAR_ADVANCE_STEPS = 8
