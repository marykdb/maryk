package maryk.datastore.rocksdb.processors

import maryk.core.extensions.bytes.initIntByVar
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.references.IsMapReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.SetReference
import maryk.core.values.IsValuesGetter
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.rocksdb.processors.helpers.requireVersionedValue
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.shared.readValue
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.helpers.convertToValue
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ReadOptions
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.RocksDBDataStore
import maryk.datastore.rocksdb.processors.helpers.readFilterStructure
import maryk.datastore.shared.requiresStoredReferenceStructure
import maryk.datastore.shared.requiresStoredStructure
import kotlin.math.max

/** Reads requested values from the RocksDB [db] for [key] in [columnFamilies] */
internal class StoreValuesGetter(
    var key: ByteArray?,
    val dataStore: RocksDBDataStore,
    val columnFamilies: TableColumnFamilies,
    val readOptions: ReadOptions,
    private val captureVersion: Boolean = false,
    private val decryptValue: DecryptValue? = null
) : IsValuesGetter {
    private val db get() = dataStore.db
    private val cache = mutableMapOf<IsPropertyReference<*, *, *>, Any?>()

    internal var lastVersion: ULong? = null

    /** Set the StoreValuesGetter to get the values for [key] */
    fun moveToKey(key: ByteArray) {
        this.key = key
        lastVersion = null
        cache.clear()
    }

    override fun <T : Any, D : IsPropertyDefinition<T>, C : Any> get(propertyReference: IsPropertyReference<T, D, C>): T? {
        val currentKey = key ?: return null

        if (cache.containsKey(propertyReference)) {
            @Suppress("UNCHECKED_CAST")
            return cache[propertyReference] as T?
        }

        val value = when {
            propertyReference is IsMapReference<*, *, *, *> -> {
                @Suppress("UNCHECKED_CAST")
                readMapValue(currentKey, propertyReference as IsMapReference<Any, Any, IsPropertyContext, *>?) as T?
            }

            propertyReference is SetReference<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                DBIterator(db.newIterator(columnFamilies.table, readOptions)).use { iterator ->
                    iterator.readCurrentSet(currentKey, propertyReference as SetReference<Any, IsPropertyContext>)
                } as T?
            }

            requiresStoredReferenceStructure(propertyReference) -> {
                @Suppress("UNCHECKED_CAST")
                DBAccessor(dataStore).use { accessor ->
                    accessor.readFilterStructure(columnFamilies, readOptions, currentKey, propertyReference, null, null)
                } as T?
            }

            else -> {
                val reference = currentKey + propertyReference.toStorageByteArray()
                val valueAsBytes = db.get(columnFamilies.table, readOptions, reference)
                valueAsBytes?.let { storedValue ->
                    try {
                        requireVersionedValue(storedValue)
                        val version = if (captureVersion) {
                            storedValue.readVersionBytes()
                        } else {
                            null
                        }
                        val convertedValue = if (decryptValue == null) {
                            storedValue.convertToValue(
                                propertyReference,
                                VERSION_BYTE_SIZE,
                                storedValue.size - VERSION_BYTE_SIZE
                            )
                        } else {
                            val plainValue = decryptValue(currentKey, propertyReference.toStorageByteArray(), storedValue, VERSION_BYTE_SIZE, storedValue.size - VERSION_BYTE_SIZE)
                            plainValue.convertToValue(propertyReference, 0, plainValue.size)
                        }
                        version?.let { exactVersion ->
                            this.lastVersion = this.lastVersion?.let {
                                max(it, exactVersion)
                            }
                                ?: exactVersion
                        }
                        convertedValue
                    } catch (error: Throwable) {
                        error.rethrowIfFatal()
                        if (!error.isSkippableDataError()) {
                            throw error
                        }
                        null
                    }
                }
            }
        }

        cache[propertyReference] = value
        return value
    }

    private fun readMapValue(
        key: ByteArray,
        propertyReference: IsMapReference<Any, Any, IsPropertyContext, *>?
    ): Map<Any, Any>? {
        if (propertyReference == null) return null
        val mapDefinition = propertyReference.propertyDefinition.definition
        val mapValueDefinition = mapDefinition.valueDefinition
        if (mapValueDefinition.requiresStoredStructure()) {
            @Suppress("UNCHECKED_CAST")
            return DBAccessor(dataStore).use { accessor ->
                accessor.readFilterStructure(columnFamilies, readOptions, key, propertyReference, null, null) as? Map<Any, Any>
            }
        }
        val mapPrefix = key + propertyReference.toStorageByteArray()
        val map = linkedMapOf<Any, Any>()

        DBIterator(db.newIterator(columnFamilies.table, readOptions)).use { iterator ->
            iterator.seek(mapPrefix)
            while (iterator.isValid()) {
                val qualifier = iterator.key()
                if (!qualifier.matchesRangePart(0, mapPrefix)) break

                val mapKey = try {
                    var readIndex = mapPrefix.size
                    val mapKeyLength = initIntByVar { qualifier[readIndex++] }
                    val keyValue = mapDefinition.keyDefinition.readStorageBytes(mapKeyLength) { qualifier[readIndex++] }
                    if (readIndex != qualifier.size) {
                        iterator.next()
                        continue
                    }
                    keyValue
                } catch (error: Throwable) {
                    error.rethrowIfFatal()
                    if (!error.isSkippableDataError()) {
                        throw error
                    }
                    iterator.next()
                    continue
                }

                try {
                    val storedValue = iterator.value()
                    requireVersionedValue(storedValue)
                    val value = if (decryptValue == null) {
                        var valueReadIndex = VERSION_BYTE_SIZE
                        readValue(mapValueDefinition, { storedValue[valueReadIndex++] }) { storedValue.size - valueReadIndex }
                    } else {
                        val recordKey = key
                        val valueBytes = decryptValue(recordKey, qualifier.copyOfRange(recordKey.size, qualifier.size), storedValue, VERSION_BYTE_SIZE, storedValue.size - VERSION_BYTE_SIZE)
                        var valueReadIndex = 0
                        readValue(mapValueDefinition, { valueBytes[valueReadIndex++] }) { valueBytes.size - valueReadIndex }
                    }
                        ?: run {
                            iterator.next()
                            continue
                        }
                    map[mapKey] = value
                } catch (error: Throwable) {
                    error.rethrowIfFatal()
                    if (!error.isSkippableDataError()) {
                        throw error
                    }
                    iterator.next()
                    continue
                }
                iterator.next()
            }
        }

        return map.takeIf { it.isNotEmpty() }
    }
}
