package maryk.datastore.indexeddb.processors

import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.MATCH
import maryk.core.processors.datastore.matchers.IsQualifierMatcher
import maryk.core.processors.datastore.matchers.QualifierExactMatcher
import maryk.core.processors.datastore.matchers.QualifierFuzzyMatcher
import maryk.core.processors.datastore.matchers.ReferencedQualifierMatcher
import maryk.core.properties.definitions.IsComparableDefinition
import maryk.core.properties.definitions.IsSerializablePropertyDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.index.stringIndexTransform
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.references.MapAnyKeyReference
import maryk.core.properties.references.MapKeyReference
import maryk.core.properties.references.MapValueReference
import maryk.core.properties.references.SetAnyValueReference
import maryk.core.properties.references.SetItemReference
import maryk.core.properties.references.SimpleTypedValueReference
import maryk.core.properties.references.TypedValueReference
import maryk.core.properties.references.TypeReference
import maryk.core.properties.references.getRetainedPropertyReference
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Exists
import maryk.core.query.filters.FilterType
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.GreaterThanEquals
import maryk.core.query.filters.GeoWithinBox
import maryk.core.query.filters.GeoWithinRadius
import maryk.core.query.filters.GeoWithinPolygon
import maryk.core.query.filters.IsFilter
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.LessThanEquals
import maryk.core.query.filters.Not
import maryk.core.query.filters.Or
import maryk.core.query.filters.Prefix
import maryk.core.query.filters.Range
import maryk.core.query.filters.RegEx
import maryk.core.query.filters.ValueIn
import maryk.core.query.filters.matchesFilter
import maryk.core.values.Values
import maryk.datastore.indexeddb.IndexedDbByteStore
import maryk.datastore.indexeddb.IndexedDbDataStore
import maryk.datastore.indexeddb.createObjectRowKeyPrefix
import maryk.datastore.indexeddb.readCurrentValues
import maryk.datastore.indexeddb.readRecord
import maryk.datastore.indexeddb.getBatch
import maryk.datastore.indexeddb.tableQualifierFromRowKey
import maryk.datastore.shared.UniqueException
import maryk.datastore.shared.hasStoredReferenceValue
import maryk.datastore.shared.hasStoredValuePayload
import maryk.datastore.shared.helpers.convertToValueOrNull
import maryk.datastore.shared.readStoredReferenceValue
import maryk.datastore.shared.requiresStorageParentMarker
import maryk.datastore.shared.requiresStoredReferenceStructure
import maryk.datastore.shared.storageReferenceParents
import maryk.datastore.shared.storedTypeIndex
import maryk.lib.extensions.compare.matchesRangePart

internal suspend fun IndexedDbDataStore.scanTableRows(
    tableStoreName: String,
    keyBytes: ByteArray,
): List<Pair<ByteArray, ByteArray>> {
    val rowKeyPrefix = createObjectRowKeyPrefix(keyBytes)
    return byteStore.scan(
        storeName = tableStoreName,
        startKey = rowKeyPrefix,
        endKey = keyPrefixUpperBound(rowKeyPrefix),
        includeEnd = false,
    ).filter { (rowKey, _) ->
        rowKey.matchesRangePart(0, rowKeyPrefix, sourceLength = rowKey.size, length = rowKeyPrefix.size)
    }
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.collectCurrentIndexRows(
    dataModel: DM,
    keyBytes: ByteArray,
): List<ByteArray> {
    val indexes = dataModel.Meta.indexes ?: return emptyList()
    if (indexes.isEmpty()) return emptyList()
    val values = readCurrentValuesDecrypted(byteStore, dataModel, "t:${getDataModelId(dataModel)}", keyBytes, null)
        ?: return emptyList()
    val rows = mutableListOf<ByteArray>()
    indexes.forEach { index ->
        index.toStorageByteArraysForIndex(values, keyBytes).forEach { valueAndKey ->
            rows += createIndexRowKey(index.referenceStorageByteArray.bytes, valueAndKey)
        }
    }
    return rows
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.collectCurrentUniqueRows(
    dataModel: DM,
    modelId: UInt,
    tableStoreName: String,
    uniqueStoreName: String,
    keyBytes: ByteArray,
    uniqueStore: IndexedDbByteStore = byteStore,
    tableRows: List<Pair<ByteArray, ByteArray>>? = null,
): List<IndexedDbUniqueRow> {
    val rows = mutableListOf<IndexedDbUniqueRow>()
    for ((rowKey, rowValue) in tableRows ?: scanTableRows(tableStoreName, keyBytes)) {
        val qualifier = tableQualifierFromRowKey(rowKey, keyBytes)
        var index = 0
        val reference = dataModel.getRetainedPropertyReference(qualifier.size) { qualifier[index++] } ?: continue
        val definition = reference.comparablePropertyDefinition
        if (definition is IsComparableDefinition<*, *> && definition.unique) {
            val encodedValue = sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, rowValue)
            val uniqueKeys = sensitiveFields.mapUniqueValueByteCandidates(modelId, qualifier, encodedValue)
                .map { uniqueValue -> createUniqueRowKey(qualifier, uniqueValue) }
            rows += IndexedDbUniqueRow(
                uniqueKey = uniqueKeys.first(),
                keyBytes = keyBytes,
                qualifier = qualifier,
                candidateKeys = uniqueKeys,
                existingKeys = emptyList(),
            )
        }
    }
    val owners = uniqueStore.getBatch(uniqueStoreName, rows.flatMap { it.candidateKeys })
    var ownerIndex = 0
    return rows.map { row ->
        row.copy(existingKeys = row.candidateKeys.filter {
            owners[ownerIndex++]?.contentEquals(keyBytes) == true
        })
    }
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.validateUniqueRows(
    dataModel: DM,
    keyBytes: ByteArray,
    uniqueStoreName: String,
    uniqueRows: List<IndexedDbUniqueRow>,
    allowSameOwner: Boolean = true,
) {
    if (uniqueRows.isEmpty()) return
    if (uniqueRows.size == 1 && uniqueRows[0].candidateKeys.size == 1) {
        val row = uniqueRows[0]
        val existing = byteStore.get(uniqueStoreName, row.candidateKeys[0])
        if (existing != null && (!allowSameOwner || !existing.contentEquals(keyBytes))) {
            throw UniqueException(row.qualifier, dataModel.key(existing))
        }
        return
    }
    var rowIndex = 0
    var candidateIndex = 0
    while (rowIndex < uniqueRows.size) {
        val keys = ArrayList<ByteArray>(minOf(256, uniqueRows.size))
        val qualifiers = ArrayList<ByteArray>(minOf(256, uniqueRows.size))
        while (keys.size < 256 && rowIndex < uniqueRows.size) {
            val row = uniqueRows[rowIndex]
            if (candidateIndex == row.candidateKeys.size) {
                rowIndex++
                candidateIndex = 0
            } else {
                keys += row.candidateKeys[candidateIndex++]
                qualifiers += row.qualifier
                if (candidateIndex == row.candidateKeys.size) {
                    rowIndex++
                    candidateIndex = 0
                }
            }
        }
        if (keys.isEmpty()) break
        val owners = byteStore.getBatch(uniqueStoreName, keys)
        for (index in owners.indices) {
            val existing = owners[index] ?: continue
            if (!allowSameOwner || !existing.contentEquals(keyBytes)) {
                throw UniqueException(qualifiers[index], dataModel.key(existing))
            }
        }
    }
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.readCurrentValuesDecrypted(
    byteStore: IndexedDbByteStore,
    dataModel: DM,
    tableStoreName: String,
    keyBytes: ByteArray,
    select: RootPropRefGraph<DM>?,
): Values<DM>? = byteStore.readCurrentValues(dataModel, tableStoreName, keyBytes, select) { qualifier, value ->
    sensitiveFields.decryptValueIfNeeded(getDataModelId(dataModel), keyBytes, qualifier, value)
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.readRecordDecrypted(
    byteStore: IndexedDbByteStore,
    dataModel: DM,
    keyStoreName: String,
    tableStoreName: String,
    keyBytes: ByteArray,
    select: RootPropRefGraph<DM>?,
): ValuesWithMetaData<DM>? = byteStore.readRecord(
    dataModel,
    keyStoreName,
    tableStoreName,
    keyBytes,
    select,
) { qualifier, value ->
    sensitiveFields.decryptValueIfNeeded(getDataModelId(dataModel), keyBytes, qualifier, value)
}
internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.readCurrentSnapshotDecrypted(
    byteStore: IndexedDbByteStore,
    dataModel: DM,
    keyStoreName: String,
    keyBytes: ByteArray,
    select: RootPropRefGraph<DM>?,
): ValuesWithMetaData<DM>? = byteStore.readCurrentSnapshot(
    dataModel,
    keyStoreName,
    keyBytes,
    select,
) { qualifier, value ->
    sensitiveFields.decryptValueIfNeeded(getDataModelId(dataModel), keyBytes, qualifier, value)
}
internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.readHistoricRecordDecrypted(
    byteStore: IndexedDbByteStore,
    dataModel: DM,
    storeName: String,
    keyBytes: ByteArray,
    toVersion: ULong,
    select: RootPropRefGraph<DM>?,
    requireExactVersion: Boolean = false,
): ValuesWithMetaData<DM>? = byteStore.readHistoricRecord(
    dataModel,
    storeName,
    keyBytes,
    toVersion,
    select,
    requireExactVersion,
) { qualifier, value ->
    sensitiveFields.decryptValueIfNeeded(getDataModelId(dataModel), keyBytes, qualifier, value)
}
internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.valuesMatchFilter(
    values: Values<DM>,
    filter: IsFilter?,
    toVersion: ULong?,
    normalizingIndex: IsIndexable? = null,
): Boolean {
    if (filter == null) return true
    return if (filter.hasReferencedQualifier()) {
        valuesMatchReferencedFilter(values, filter, toVersion, normalizingIndex)
    } else {
        values.matchesLocalFilter(filter, normalizingIndex)
    }
}

private fun Values<*>.matchesLocalFilter(filter: IsFilter, normalizingIndex: IsIndexable?): Boolean =
    matches(filter) { reference, value -> normalizingIndex.normalizeFilterValue(reference, value) }

private fun IsIndexable?.normalizeFilterValue(reference: AnyPropertyReference, value: Any?): Any? =
    if (value is String) this?.stringIndexTransform(reference)?.apply(value) ?: value else value

private suspend fun <DM : IsRootDataModel> IndexedDbDataStore.valuesMatchReferencedFilter(
    values: Values<DM>,
    filter: IsFilter,
    toVersion: ULong?,
    normalizingIndex: IsIndexable?,
): Boolean {
    suspend fun match(reference: AnyPropertyReference, predicate: IsFilter): Boolean {
        val referenced = reference.toQualifierMatcher().referencedMatcher()
            ?: return values.matchesLocalFilter(predicate, normalizingIndex)
        return matchReferencedProperty(values, referenced, toVersion) { actual ->
            val operand = if (reference is MapKeyReference<*, *, *> && actual != null) reference.key else actual
            matchesFilter(
                predicate,
                valueMatcher = { _, matcher -> matcher(operand) },
                normalizer = { propertyReference, value -> normalizingIndex.normalizeFilterValue(propertyReference, value) },
            )
        }
    }

    return when (filter.filterType) {
        FilterType.And -> (filter as And).filters.all {
            valuesMatchReferencedFilter(values, it, toVersion, normalizingIndex)
        }
        FilterType.Or -> (filter as Or).filters.any {
            valuesMatchReferencedFilter(values, it, toVersion, normalizingIndex)
        }
        FilterType.Not -> (filter as Not).filters.none {
            valuesMatchReferencedFilter(values, it, toVersion, normalizingIndex)
        }
        FilterType.Exists -> (filter as Exists).references.all { reference ->
            val referenced = reference.toQualifierMatcher().referencedMatcher()
            if (referenced != null) {
                matchReferencedProperty(values, referenced, toVersion) { it != null }
            } else {
                @Suppress("UNCHECKED_CAST")
                val local = reference as IsPropertyReference<*, IsSerializablePropertyDefinition<*, *>, *>
                values.matchesLocalFilter(Exists(local), normalizingIndex)
            }
        }
        FilterType.Equals -> (filter as Equals).referenceValuePairs.all {
            match(it.reference, Equals(it))
        }
        FilterType.LessThan -> (filter as LessThan).referenceValuePairs.all {
            match(it.reference, LessThan(it))
        }
        FilterType.LessThanEquals -> (filter as LessThanEquals).referenceValuePairs.all {
            match(it.reference, LessThanEquals(it))
        }
        FilterType.GreaterThan -> (filter as GreaterThan).referenceValuePairs.all {
            match(it.reference, GreaterThan(it))
        }
        FilterType.GreaterThanEquals -> (filter as GreaterThanEquals).referenceValuePairs.all {
            match(it.reference, GreaterThanEquals(it))
        }
        FilterType.Prefix -> (filter as Prefix).referenceValuePairs.all {
            match(it.reference, Prefix(it))
        }
        FilterType.Range -> (filter as Range).referenceValuePairs.all {
            match(it.reference, Range(it))
        }
        FilterType.RegEx -> (filter as RegEx).referenceValuePairs.all {
            match(it.reference, RegEx(it))
        }
        FilterType.ValueIn -> (filter as ValueIn).referenceValuePairs.all {
            match(it.reference, ValueIn(it))
        }
        FilterType.GeoWithinBox -> match((filter as GeoWithinBox).reference, filter)
        FilterType.GeoWithinRadius -> match((filter as GeoWithinRadius).reference, filter)
        FilterType.GeoWithinPolygon -> match((filter as GeoWithinPolygon).reference, filter)
        FilterType.Matches,
        FilterType.MatchesPrefix,
        FilterType.MatchesRegEx -> values.matchesLocalFilter(filter, normalizingIndex)
    }
}

internal suspend fun <DM : IsRootDataModel> IndexedDbDataStore.matchReferencedProperty(
    values: Values<DM>,
    referencedMatcher: ReferencedQualifierMatcher,
    toVersion: ULong?,
    valueMatcher: (Any?) -> Boolean,
): Boolean {
    val reference = referencedMatcher.reference
    @Suppress("UNCHECKED_CAST")
    val keys = values[reference as IsPropertyReference<Any, *, *>]
    return when (keys) {
        is Key<*> -> matchReferencedKey(keys, referencedMatcher, toVersion, valueMatcher)
        is Collection<*> -> keys.any { it is Key<*> && matchReferencedKey(it, referencedMatcher, toVersion, valueMatcher) }
        else -> false
    }
}

private suspend fun IndexedDbDataStore.matchReferencedKey(
    key: Key<*>, referencedMatcher: ReferencedQualifierMatcher, toVersion: ULong?, valueMatcher: (Any?) -> Boolean,
): Boolean {
    val model = referencedMatcher.reference.propertyDefinition.definition.dataModel
    val rows = readStorageRows(model, key.bytes, toVersion) ?: return false
    return matchQualifierOnRows(getDataModelId(model), key.bytes, rows, referencedMatcher.qualifierMatcher, toVersion, valueMatcher)
}

internal suspend fun IndexedDbDataStore.readStorageRows(
    dataModel: IsRootDataModel,
    keyBytes: ByteArray,
    toVersion: ULong?,
): List<Pair<ByteArray, ByteArray>>? {
    val modelId = getDataModelId(dataModel)
    if (toVersion != null) {
        val snapshot = byteStore.readHistoricSnapshotBytes("ht:$modelId", keyBytes, toVersion) ?: return null
        return decodeHistoricSnapshot(snapshot).second
    }

    val snapshot = byteStore.get("k:$modelId", keyBytes)
    if (snapshot != null && snapshot.size > 17) {
        val (meta, rows) = decodeCurrentSnapshot(snapshot)
        if (!meta.isDeleted || rows.isNotEmpty()) return rows
    }

    return byteStore.scanObjectScopedRows("t:$modelId", keyBytes).map { (rowKey, rowValue) ->
        tableQualifierFromRowKey(rowKey, keyBytes) to rowValue
    }
}

internal suspend fun IndexedDbDataStore.matchQualifierOnRows(
    modelId: UInt,
    keyBytes: ByteArray,
    rows: List<Pair<ByteArray, ByteArray>>,
    qualifierMatcher: IsQualifierMatcher,
    toVersion: ULong? = null,
    valueMatcher: (Any?) -> Boolean,
): Boolean {
    val reference = qualifierMatcher.referenceForMatch() ?: return false
    val model = dataModelsById.getValue(modelId)

    suspend fun decrypted(qualifier: ByteArray, bytes: ByteArray): ByteArray =
        sensitiveFields.decryptValueIfNeeded(modelId, keyBytes, qualifier, bytes)

    suspend fun activeType(actualReference: AnyPropertyReference): Boolean {
        for (part in (listOf(actualReference) + storageReferenceParents(actualReference)).asReversed()) {
            val expected = when (part) {
                is TypedValueReference<*, *, *> -> part.type.index
                is SimpleTypedValueReference<*, *, *> -> part.type.index
                else -> continue
            }
            val parent = when (part) {
                is TypedValueReference<*, *, *> -> part.parentReference
                is SimpleTypedValueReference<*, *, *> -> part.parentReference
                else -> null
            } ?: return false
            val qualifier = parent.toStorageByteArray()
            val bytes = rows.firstOrNull { it.first.contentEquals(qualifier) }?.second ?: return false
            if (storedTypeIndex(decrypted(qualifier, bytes)) != expected) return false
        }
        return true
    }

    suspend fun structure(actualReference: AnyPropertyReference): Any? {
        val qualifier = actualReference.toStorageByteArray()
        val raw = rows.firstOrNull { it.first.contentEquals(qualifier) }?.second ?: return null
        val selected = mutableListOf<Pair<ByteArray, ByteArray>>()
        val value = decrypted(qualifier, raw)
        if (!hasStoredReferenceValue(actualReference, value, 0, value.size)) return null
        for (parent in storageReferenceParents(actualReference)) {
            val parentQualifier = parent.toStorageByteArray()
            val parentRaw = rows.firstOrNull { it.first.contentEquals(parentQualifier) }?.second
            val parentValue = parentRaw?.let { decrypted(parentQualifier, it) }
            if (parentValue != null && hasStoredReferenceValue(parent, parentValue, 0, parentValue.size)) {
                selected += parentQualifier to parentValue
            } else if (requiresStorageParentMarker(parent)) return null
        }
        for ((childQualifier, childValue) in rows) {
            if (childQualifier.matchesRangePart(0, qualifier)) selected += childQualifier to decrypted(childQualifier, childValue)
        }
        return model.readStoredReferenceValue(actualReference, selected)
    }

    for ((qualifier, valueBytes) in rows) {
        val matched = when (qualifierMatcher) {
            is QualifierExactMatcher -> qualifier.contentEquals(qualifierMatcher.qualifier)
            is QualifierFuzzyMatcher -> qualifierMatcher.isMatch(qualifier, 0) == MATCH
        }
        if (!matched) continue
        var index = 0
        val actualReference = if (reference is SimpleTypedValueReference<*, *, *> || reference is TypeReference<*, *, *>) reference else
            model.getPropertyReferenceByStorageBytes(qualifier.size, { qualifier[index++] })
        if (!activeType(actualReference) || !hasStoredValuePayload(actualReference.comparablePropertyDefinition, valueBytes, 0, valueBytes.size)) continue
        val value = when {
            (reference is MapAnyKeyReference<*, *, *> || reference is MapKeyReference<*, *, *>) && actualReference is MapValueReference<*, *, *> -> actualReference.key
            reference is SetAnyValueReference<*, *> && actualReference is SetItemReference<*, *> -> actualReference.value
            requiresStoredReferenceStructure(actualReference) -> structure(actualReference)
            else -> {
                @Suppress("UNCHECKED_CAST")
                decrypted(qualifier, valueBytes).convertToValueOrNull(reference as IsPropertyReference<Any, *, *>)
            }
        }
        val next = qualifierMatcher.referencedMatcher()
        if (next != null) {
            if (value is Key<*> && matchReferencedKey(value, next, toVersion, valueMatcher)) return true
        } else if (valueMatcher(value)) return true
    }
    return false
}
