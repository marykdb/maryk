package maryk.datastore.foundationdb.processors.helpers

import maryk.core.exceptions.RequestException
import maryk.core.models.emptyValues
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.enum.MultiTypeEnum
import maryk.core.properties.references.EmbeddedValuesPropertyRef
import maryk.core.properties.references.IncMapReference
import maryk.core.properties.references.IsMapReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.IsPropertyReferenceWithParent
import maryk.core.properties.references.ListItemReference
import maryk.core.properties.references.TypedPropertyReference
import maryk.core.properties.references.ListReference
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.references.MultiTypePropertyReference
import maryk.core.properties.references.SetItemReference
import maryk.core.properties.references.SetReference
import maryk.core.properties.references.TypedValueReference
import maryk.core.properties.references.toListIndex
import maryk.core.properties.types.Key
import maryk.core.properties.types.TypedValue
import maryk.core.properties.types.invoke
import maryk.datastore.foundationdb.FoundationDBDataStore
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.processors.HISTORIC_DELETE_MARKER
import maryk.datastore.shared.StoredPropertyDeleteMarker
import maryk.datastore.shared.hasStoredValuePayload
import maryk.datastore.shared.readValue
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.lib.extensions.compare.matchesRangePart

/**
 * Delete all values under the given [reference] for [key].
 * - Validates previous vs null via [handlePreviousValue].
 * - Maintains unique indexes for comparable unique values.
 * - Writes history tombstones when using [HistoricTableDirectories].
 * Returns true if anything was deleted.
 */
internal fun <T : Any> FoundationDBDataStore.deleteByReference(
    dataModelId: UInt,
    tr: Transaction,
    tableDirs: IsTableDirectories,
    key: Key<*>,
    reference: IsPropertyReference<T, IsPropertyDefinition<T>, *>,
    referenceBytes: ByteArray,
    versionBytes: ByteArray,
    handlePreviousValue: ((prevValue: T?) -> Unit)? = null,
): Boolean {
    if (reference is TypedValueReference<*, *, *>) {
        throw RequestException("Type Reference not allowed for deletes. Use the multi type parent.")
    }

    // Special cases for collection item deletions
    when (reference) {
        is MapValueReference<*, *, *> -> {
            @Suppress("UNCHECKED_CAST")
            val parentRef = reference.parentReference as IsPropertyReference<Map<Any, Any>, IsPropertyDefinition<Map<Any, Any>>, *>
            @Suppress("UNCHECKED_CAST")
            val mapDefinition = reference.mapDefinition as IsMapDefinition<Any, Any, IsPropertyContext>
            val current = getCurrentValuesForPrefix(tr, tableDirs, key, referenceBytes)
            val directValue = current.firstOrNull { it.first.contentEquals(referenceBytes) }?.second ?: return false
            requireVersionedValue(directValue)
            if (!hasStoredValuePayload(reference.comparablePropertyDefinition, directValue, VERSION_BYTE_SIZE, directValue.size - VERSION_BYTE_SIZE)) return false

            // Decrement count
            withCountUpdate(tr, tableDirs, key, parentRef, -1, versionBytes) { newCount ->
                mapDefinition.validateSize(newCount) { parentRef }
            }

            // Collect current values under this map value and delete or mark deleted
            val isIncMap = reference.parentReference is IncMapReference<*, *, *>
            var changed = false
            for ((qualifier, _) in current) {
                if (isIncMap && qualifier.contentEquals(referenceBytes)) {
                    // Keep record for incrementing map; mark as deleted instead of clearing
                    setValue(tr, tableDirs, key.bytes, qualifier, versionBytes, StoredPropertyDeleteMarker)
                } else {
                    tr.clearFieldChunks(tableDirs, key.bytes, qualifier, versionBytes)
                    tr.clear(packKey(tableDirs.tablePrefix, key.bytes, qualifier))
                    writeHistoricTable(tr, tableDirs, key.bytes, qualifier, versionBytes, HISTORIC_DELETE_MARKER)
                }
                changed = true
            }
            return changed
        }
        is ListItemReference<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            val listRef = reference.parentReference as TypedPropertyReference<List<Any>>
            val original = tr.getList(tableDirs, key, listRef,
                { modelId, value, offset, length, recordKey, qualifier -> decryptValueIfNeeded(modelId, recordKey, qualifier, value, offset, length) })
            if (reference.index >= original.size.toUInt()) {
                // Nothing to delete
                return false
            }
            val newList = original.toMutableList().apply { removeAt(reference.index.toListIndex()) }
            // Validate list size/content before writing
            @Suppress("UNCHECKED_CAST")
            listRef.propertyDefinition.validateWithRef(original, newList) { listRef }
            val changed = setListValue(tr, tableDirs, key, listRef, newList, original.size, versionBytes)
            return changed
        }
        is SetItemReference<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            val setRef = reference.parentReference as TypedPropertyReference<Set<Any>>
            tr.get(packKey(tableDirs.tablePrefix, key.bytes, referenceBytes)).awaitResult() ?: return false
            // Decrement count
            @Suppress("UNCHECKED_CAST")
            withCountUpdate(tr, tableDirs, key, setRef, -1, versionBytes) { newCount ->
                (setRef.comparablePropertyDefinition as IsSetDefinition<Any, IsPropertyContext>).validateSize(newCount) { setRef }
            }

            // Delete single item
            tr.clearFieldChunks(tableDirs, key.bytes, referenceBytes, versionBytes)
            tr.clear(packKey(tableDirs.tablePrefix, key.bytes, referenceBytes))
            writeHistoricTable(tr, tableDirs, key.bytes, referenceBytes, versionBytes, HISTORIC_DELETE_MARKER)
            return true
        }
        else -> {}
    }

    // Collect current values under this prefix
    val current = getCurrentValuesForPrefix(tr, tableDirs, key, referenceBytes)

    // If there is a direct value at top (exact qualifier), compute a synthetic prev value for complex types
    current.firstOrNull { it.first.contentEquals(referenceBytes) }?.let { (_, prev) ->
        val syntheticPrev: Any = when (reference) {
            is IsMapReference<*, *, *, *> -> mapOf<Any, Any>()
            is ListReference<*, *> -> listOf<Any>()
            is SetReference<*, *> -> setOf<Any>()
            is EmbeddedValuesPropertyRef<*, *> ->
                reference.propertyDefinition.definition.dataModel.emptyValues()
            is MultiTypePropertyReference<*, *, *, *, *> -> withDecryptedValueIfNeeded(
                dataModelId, key.bytes, referenceBytes, prev, VERSION_BYTE_SIZE, prev.size - VERSION_BYTE_SIZE
            ) { bytes, offset, length ->
                var ri = offset
                val read = readValue(reference.comparablePropertyDefinition, { bytes[ri++] }) { offset + length - ri }
                when (read) {
                    is TypedValue<*, *> -> read as Any
                    is MultiTypeEnum<*> -> read(Unit) as Any
                    else -> read as Any
                }
            }
            else -> withDecryptedValueIfNeeded(
                dataModelId, key.bytes, referenceBytes, prev, VERSION_BYTE_SIZE, prev.size - VERSION_BYTE_SIZE
            ) { bytes, offset, length -> decodePrevForDelete(reference, bytes, offset, length) as Any }
        }
        @Suppress("UNCHECKED_CAST")
        handlePreviousValue?.invoke(syntheticPrev as T?)
    }

    // Maintain unique index for top-level comparable unique values
    val comparableDef = reference.comparablePropertyDefinition
    if (comparableDef is IsComparableDefinition<*, *> && comparableDef.unique) {
        deleteCurrentUniqueIndexEntryForKey(tr, tableDirs, referenceBytes, key.bytes, versionBytes)
    }

    // Delete current values in normal table and write tombstones in history
    deletePrefixWithTombstones(tr, tableDirs, key, referenceBytes, versionBytes)

    return current.isNotEmpty()
}

private fun deleteCurrentUniqueIndexEntryForKey(
    tr: Transaction,
    tableDirs: IsTableDirectories,
    reference: ByteArray,
    key: ByteArray,
    versionBytes: ByteArray
) {
    val prefix = packKey(tableDirs.uniquePrefix, reference)
    val iterator = tr.getRange(Range.startsWith(prefix)).iterator()

    while (iterator.hasNext()) {
        val kv = iterator.nextBlocking()
        if (
            kv.value.size == VERSION_BYTE_SIZE + key.size &&
            kv.value.matchesRangePart(VERSION_BYTE_SIZE, key)
        ) {
            tr.clear(kv.key)
            val uniqueRef = kv.key.copyOfRange(tableDirs.uniquePrefix.size, kv.key.size)
            writeHistoricUniqueRelease(tr, tableDirs, uniqueRef, versionBytes)
            break
        }
    }
}
