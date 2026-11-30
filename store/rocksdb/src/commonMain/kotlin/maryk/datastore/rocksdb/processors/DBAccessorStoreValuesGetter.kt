package maryk.datastore.rocksdb.processors

import maryk.core.extensions.bytes.initIntByVar
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.definitions.IsStorageBytesEncodable
import maryk.core.properties.references.IsMapReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.SetReference
import maryk.core.values.IsValuesGetter
import maryk.datastore.rocksdb.DBAccessor
import maryk.datastore.rocksdb.DBIterator
import maryk.datastore.rocksdb.HistoricTableColumnFamilies
import maryk.datastore.rocksdb.TableColumnFamilies
import maryk.datastore.rocksdb.processors.helpers.HistoricalTableReader
import maryk.datastore.rocksdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.rocksdb.processors.helpers.getValue
import maryk.datastore.rocksdb.processors.helpers.readFilterStructure
import maryk.datastore.rocksdb.processors.helpers.readVersionBytes
import maryk.datastore.rocksdb.processors.helpers.requireVersionedValue
import maryk.datastore.shared.isSkippableDataError
import maryk.datastore.shared.hasStoredValuePayload
import maryk.datastore.shared.requiresStoredReferenceStructure
import maryk.datastore.shared.requiresStoredStructure
import maryk.datastore.shared.readValue
import maryk.datastore.shared.rethrowIfFatal
import maryk.datastore.shared.helpers.convertToValue
import maryk.lib.extensions.compare.matchesRangePart
import maryk.rocksdb.ReadOptions
import kotlin.math.max

/**
 * A values getter which searches on the passed DBAccessor or Transaction
 */
internal class DBAccessorStoreValuesGetter(
    val columnFamilies: TableColumnFamilies,
    val readOptions: ReadOptions,
    private val captureVersion: Boolean = false
) : IsValuesGetter, AutoCloseable {
    private val cache = mutableMapOf<IsPropertyReference<*, *, *>, Any?>()

    private var toVersion: ULong? = ULong.MAX_VALUE
    internal var lastVersion: ULong? = null
    private var historicalReader: HistoricalTableReader? = null

    lateinit var dbAccessor: DBAccessor
    lateinit var key: ByteArray

    /** Set the getter to get the values for [key] from [dbAccessor] until [toVersion] */
    fun moveToKey(key: ByteArray, dbAccessor: DBAccessor, toVersion: ULong? = null) {
        this.key = key
        this.dbAccessor = dbAccessor
        this.toVersion = toVersion
        this.lastVersion = null
        cache.clear()
        historicalReader?.close()
        historicalReader = toVersion?.let {
            (columnFamilies as? HistoricTableColumnFamilies)?.let { historicColumnFamilies ->
                HistoricalTableReader(dbAccessor, historicColumnFamilies, readOptions, toVersion)
            }
        }
    }

    /** Get latest value for property of [propertyReference] */
    override fun <T : Any, D : IsPropertyDefinition<T>, C : Any> get(propertyReference: IsPropertyReference<T, D, C>): T? {
        if (cache.containsKey(propertyReference)) {
            @Suppress("UNCHECKED_CAST")
            return cache[propertyReference] as T?
        }

        val value = if (propertyReference is IsMapReference<*, *, *, *> &&
            (toVersion != null || propertyReference.propertyDefinition.definition.valueDefinition.requiresStoredStructure())
        ) {
            dbAccessor.readFilterStructure(columnFamilies, readOptions, key, propertyReference, toVersion, historicalReader)
        } else when {
            toVersion == null && propertyReference is IsMapReference<*, *, *, *> -> {
                @Suppress("UNCHECKED_CAST")
                readMapValue(propertyReference as IsMapReference<Any, Any, IsPropertyContext, *>?) as T?
            }
            toVersion == null && propertyReference is SetReference<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                dbAccessor.getIterator(readOptions, columnFamilies.table).use { iterator ->
                    iterator.readCurrentSet(key, propertyReference as SetReference<Any, IsPropertyContext>)
                } as T?
            }
            requiresStoredReferenceStructure(propertyReference) ->
                dbAccessor.readFilterStructure(columnFamilies, readOptions, key, propertyReference, toVersion, historicalReader)
            else -> {
                dbAccessor.getValue(
                    columnFamilies,
                    readOptions,
                    this.toVersion,
                    key + propertyReference.toStorageByteArray(),
                    historicalReader
                ) { valueAsBytes, offset, length ->
                    (valueAsBytes.convertToValue(propertyReference, offset, length) as T?)?.also {
                        if (captureVersion) {
                            val version = valueAsBytes.readVersionBytes()
                            this.lastVersion = this.lastVersion?.let {
                                max(it, version)
                            } ?: version
                        }
                    }
                }
            }
        }

        cache[propertyReference] = value
        @Suppress("UNCHECKED_CAST")
        return value as T?
    }

    override fun close() {
        historicalReader?.close()
        historicalReader = null
    }

    private fun readMapValue(
        propertyReference: IsMapReference<Any, Any, IsPropertyContext, *>?
    ): Map<Any, Any>? {
        if (propertyReference == null) return null
        val mapDefinition = propertyReference.propertyDefinition.definition
        val mapValueDefinition = mapDefinition.valueDefinition
        val mapPrefix = key + propertyReference.toStorageByteArray()
        val map = linkedMapOf<Any, Any>()

        dbAccessor.getIterator(readOptions, columnFamilies.table).use { iterator ->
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
                    val value = dbAccessor.dataStore.withDecryptedValueIfNeeded(
                        columnFamilies.modelId,
                        key,
                        qualifier.copyOfRange(key.size, qualifier.size),
                        storedValue,
                        VERSION_BYTE_SIZE,
                        storedValue.size - VERSION_BYTE_SIZE
                    ) { valueBytes, offset, length ->
                        var valueReadIndex = offset
                        readValue(mapValueDefinition, { valueBytes[valueReadIndex++] }) { offset + length - valueReadIndex }
                    } ?: run {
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

/** Decode set members from current qualifiers, including the stored presence check. */
internal fun DBIterator.readCurrentSet(
    recordKey: ByteArray,
    reference: SetReference<Any, IsPropertyContext>,
): Set<Any>? {
    val setDefinition = reference.propertyDefinition.definition
    val setPrefix = recordKey + reference.toStorageByteArray()
    val set = linkedSetOf<Any>()

    seek(setPrefix)
    while (isValid()) {
        val qualifier = key()
        if (!qualifier.matchesRangePart(0, setPrefix)) break

        val setItem = try {
            val storedValue = value()
            requireVersionedValue(storedValue)
            val payloadSize = storedValue.size - VERSION_BYTE_SIZE
            if (!hasStoredValuePayload(setDefinition.valueDefinition, storedValue, VERSION_BYTE_SIZE, payloadSize)) {
                next()
                continue
            }
            var readIndex = setPrefix.size
            val setItemLength = initIntByVar { qualifier[readIndex++] }
            @Suppress("UNCHECKED_CAST")
            val valueDefinition = setDefinition.valueDefinition as IsStorageBytesEncodable<Any>
            val itemValue = valueDefinition.readStorageBytes(setItemLength) { qualifier[readIndex++] }
            if (readIndex != qualifier.size) {
                next()
                continue
            }
            itemValue
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            if (!error.isSkippableDataError()) {
                throw error
            }
            next()
            continue
        }

        set += setItem
        next()
    }
    return set.takeIf { it.isNotEmpty() }
}
