package maryk.datastore.foundationdb.processors

import maryk.datastore.foundationdb.processors.helpers.expandField
import maryk.datastore.foundationdb.processors.helpers.isFieldManifest
import maryk.datastore.shared.decodeStoredSoftDeleteFlag
import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.initIntByVar
import maryk.core.models.IsRootDataModel
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.IsMapDefinition
import maryk.core.properties.definitions.IsSetDefinition
import maryk.core.properties.definitions.index.IsIndexable
import maryk.core.properties.definitions.wrapper.IsDefinitionWrapper
import maryk.core.properties.references.CanContainMapItemReference
import maryk.datastore.shared.helpers.readFuzzyScalarValue
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.IsPropertyReferenceForCache
import maryk.core.properties.types.Bytes
import maryk.core.values.IsValuesGetter
import maryk.core.values.IsStreamingValuesGetter
import maryk.datastore.foundationdb.HistoricTableDirectories
import maryk.datastore.foundationdb.IsTableDirectories
import maryk.datastore.foundationdb.model.modelIndexRebuildScratchKey
import maryk.datastore.foundationdb.processors.helpers.DecryptValue
import maryk.datastore.foundationdb.processors.helpers.VERSION_BYTE_SIZE
import maryk.datastore.foundationdb.processors.helpers.nextBlocking
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.decodeZeroFreeUsing01OrNull
import maryk.datastore.foundationdb.processors.helpers.decodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.isHistoricDeleteMarker
import maryk.datastore.foundationdb.processors.helpers.firstHistoricEntry
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.foundationdb.processors.helpers.packVersionedKey
import maryk.datastore.foundationdb.processors.helpers.readHLCTimestampIfExact
import maryk.datastore.foundationdb.processors.helpers.readReversedVersionBytes
import maryk.datastore.foundationdb.processors.helpers.readVersionBytes
import maryk.datastore.foundationdb.processors.helpers.withCurrentPayload
import maryk.datastore.foundationdb.processors.helpers.writeHistoricIndex
import maryk.datastore.shared.readValue
import maryk.datastore.shared.rethrowIfFatal
import maryk.foundationdb.StreamingMode
import maryk.foundationdb.Range
import maryk.foundationdb.Transaction
import maryk.foundationdb.TransactionContext
import maryk.lib.extensions.compare.matchesRangePart

private val scratchEventsMarker = byteArrayOf(0)
private val scratchStateMarker = byteArrayOf(1)
private val scratchOutputMarker = byteArrayOf(2)

internal const val INDEX_REBUILD_ROWS_PER_READ_TRANSACTION = 32
internal const val INDEX_REBUILD_BYTES_PER_READ_TRANSACTION = 64 * 1024
internal const val INDEX_REBUILD_MUTATIONS_PER_WRITE_TRANSACTION = 16

private data class RawStorageRow(
    val key: ByteArray,
    val value: ByteArray,
)

private data class RebuildSnapshot(val values: IsValuesGetter, val isDeleted: Boolean)

internal data class IndexRebuildReadTransaction(
    val rows: Int,
    val bytes: Int,
)

/** Emitted after a bounded index-mutation transaction has committed. */
internal data class IndexRebuildWriteTransaction(
    val mutations: Int,
    val bytes: Int,
)

private sealed interface IndexMutation {
    data class Current(
        val indexReference: ByteArray,
        val valueAndKey: ByteArray,
        val version: ByteArray,
    ) : IndexMutation

    data class Historic(
        val indexReference: ByteArray,
        val valueAndKey: ByteArray,
        val version: ByteArray,
        val marker: ByteArray,
        val checkEffectiveRetirement: Boolean = false,
    ) : IndexMutation
}

/**
 * Rebuild indexes in bounded FoundationDB transactions.
 *
 * A record's storage rows are read in short transactions and decoded after the transaction closes.
 * This is deliberate: arbitrary index graphs can require the materialized record, but no
 * FoundationDB read or write transaction grows with that record or its complete history.
 */
internal fun walkDataRecordsAndFillIndex(
    tc: TransactionContext,
    tableDirectories: IsTableDirectories,
    indexesToIndex: List<IsIndexable>,
    dataModel: IsRootDataModel,
    decryptValue: DecryptValue? = null,
    rowsPerReadTransaction: Int = INDEX_REBUILD_ROWS_PER_READ_TRANSACTION,
    bytesPerReadTransaction: Int = INDEX_REBUILD_BYTES_PER_READ_TRANSACTION,
    mutationsPerWriteTransaction: Int = INDEX_REBUILD_MUTATIONS_PER_WRITE_TRANSACTION,
    bytesPerWriteTransaction: Int = INDEX_REBUILD_BYTES_PER_READ_TRANSACTION,
    historicVersionsPerTransaction: Int = INDEX_REBUILD_MUTATIONS_PER_WRITE_TRANSACTION,
    historicCollectionEntriesPerTransaction: Int = INDEX_REBUILD_MUTATIONS_PER_WRITE_TRANSACTION,
    onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)? = null,
    onWriteTransaction: ((IndexRebuildWriteTransaction) -> Unit)? = null,
    onRecordMaterialized: ((ByteArray) -> Unit)? = null,
    verifyRebuildOwner: ((Transaction) -> Unit)? = null,
    historicScratchPrefix: ByteArray? = null,
    keyRange: Range? = null,
    verify: Boolean = false,
    onVerificationBatch: ((presentCurrent: Int, missingCurrent: Int, missingHistorical: Int) -> Unit)? = null,
    checkActive: () -> Unit = {},
): Int {
    if (indexesToIndex.isEmpty()) return 0
    require(rowsPerReadTransaction > 0) { "rowsPerReadTransaction must be positive" }
    require(bytesPerReadTransaction > 0) { "bytesPerReadTransaction must be positive" }
    require(mutationsPerWriteTransaction > 0) { "mutationsPerWriteTransaction must be positive" }
    require(bytesPerWriteTransaction > 0) { "bytesPerWriteTransaction must be positive" }
    require(historicVersionsPerTransaction > 0) { "historicVersionsPerTransaction must be positive" }
    require(historicCollectionEntriesPerTransaction > 0) { "historicCollectionEntriesPerTransaction must be positive" }
    val writeBatchSize = minOf(
        mutationsPerWriteTransaction,
        historicVersionsPerTransaction,
        historicCollectionEntriesPerTransaction,
    )
    val effectiveHistoricScratchPrefix = when {
        tableDirectories !is HistoricTableDirectories -> null
        historicScratchPrefix != null -> historicScratchPrefix
        else -> packKey(tableDirectories.modelPrefix, modelIndexRebuildScratchKey)
    }
    if (effectiveHistoricScratchPrefix != null && historicScratchPrefix == null) {
        tc.run { transaction ->
            verifyRebuildOwner?.invoke(transaction)
            transaction.clear(Range.startsWith(effectiveHistoricScratchPrefix))
        }
    }

    val keyCursor = RebuildRangeCursor(tc, tableDirectories.keysPrefix, rowsPerReadTransaction, bytesPerReadTransaction, keyRange)
    var writeTransactions = 0

    while (true) {
        checkActive()
        val keyRow = keyCursor.next() ?: break
        if (keyRow.key.size != tableDirectories.keysPrefix.size + dataModel.Meta.keyByteSize ||
            keyRow.value.readHLCTimestampIfExact() == null) continue

        val keyBytes = keyRow.key.copyOfRange(tableDirectories.keysPrefix.size, keyRow.key.size)
        val sink = IndexMutationSink(
            tc,
            tableDirectories,
            writeBatchSize,
            bytesPerWriteTransaction,
            verifyRebuildOwner,
            onWriteTransaction,
            verify,
            onVerificationBatch,
        )
        val materialized = materializeRecord(
            tc,
            tableDirectories,
            indexesToIndex,
            dataModel,
            keyBytes,
            rowsPerReadTransaction,
            bytesPerReadTransaction,
            decryptValue,
            onReadTransaction,
            sink,
            effectiveHistoricScratchPrefix,
            verifyRebuildOwner,
            writeBatchSize,
            bytesPerWriteTransaction,
            verify,
        )
        if (!materialized) continue
        onRecordMaterialized?.invoke(keyBytes)
        writeTransactions += sink.flush()
        if (verify && effectiveHistoricScratchPrefix != null) {
            tc.run { transaction ->
                verifyRebuildOwner?.invoke(transaction)
                transaction.clear(Range.startsWith(effectiveHistoricScratchPrefix))
            }
        }
    }

    if (effectiveHistoricScratchPrefix != null && historicScratchPrefix == null) {
        tc.run { transaction ->
            verifyRebuildOwner?.invoke(transaction)
            transaction.clear(Range.startsWith(effectiveHistoricScratchPrefix))
        }
    }
    return writeTransactions
}

private fun materializeRecord(
    tc: TransactionContext,
    tableDirectories: IsTableDirectories,
    indexesToIndex: List<IsIndexable>,
    dataModel: IsRootDataModel,
    keyBytes: ByteArray,
    rowsPerReadTransaction: Int,
    bytesPerReadTransaction: Int,
    decryptValue: DecryptValue?,
    onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
    sink: IndexMutationSink,
    historicScratchPrefix: ByteArray?,
    verifyRebuildOwner: ((Transaction) -> Unit)?,
    scratchMutationsPerTransaction: Int,
    scratchBytesPerTransaction: Int,
    verify: Boolean,
): Boolean {
    val recordPrefix = packKey(tableDirectories.tablePrefix, keyBytes)
    val latestVersion = readCurrentLatestVersion(tc, recordPrefix, onReadTransaction)
    if (latestVersion == null && tableDirectories !is HistoricTableDirectories) return false
    val currentValues = RebuildValuesGetter.current(
        tc, recordPrefix, keyBytes, tableDirectories, decryptValue, rowsPerReadTransaction, bytesPerReadTransaction, onReadTransaction,
    )
    val currentSnapshot = RebuildSnapshot(currentValues, currentValues.isDeleted())
    if (tableDirectories is HistoricTableDirectories && historicScratchPrefix != null) {
        transposeHistoricRowsToScratch(
            tc, tableDirectories, keyBytes, rowsPerReadTransaction, bytesPerReadTransaction,
            historicScratchPrefix, verifyRebuildOwner, onReadTransaction,
        )
    }
    indexesToIndex.forEach { indexable ->
        val indexReference = indexable.referenceStorageByteArray.bytes
        latestVersion?.let { currentVersion -> currentSnapshot.takeUnless { it.isDeleted }?.let { snapshot ->
            // Multiple references can emit the same physical entry, for example equivalent AnyOf labels.
            val seen = if (verify) HashSet<Bytes>() else null
            snapshot.forEachIndexValue(indexable, keyBytes) { value ->
                if (seen?.add(Bytes(value)) != false) sink.add(IndexMutation.Current(indexReference, value, currentVersion))
            }
        } }
        if (tableDirectories is HistoricTableDirectories) {
            replayHistoricIndexThroughScratch(
                tc, indexable, indexReference, keyBytes, tableDirectories,
                rowsPerReadTransaction, bytesPerReadTransaction, decryptValue,
                requireNotNull(historicScratchPrefix), sink, verifyRebuildOwner, onReadTransaction,
                scratchMutationsPerTransaction, scratchBytesPerTransaction, verify,
            )
        }
    }
    return latestVersion != null || tableDirectories is HistoricTableDirectories
}

/** A bounded cursor over immutable scratch output or schema-fenced record keys. */
private class RebuildRangeCursor(
    private val tc: TransactionContext,
    private val prefix: ByteArray,
    private val rowsPerTransaction: Int,
    private val bytesPerTransaction: Int,
    keyRange: Range? = null,
) {
    private val range = keyRange ?: Range.startsWith(prefix)
    private var page: Iterator<RawStorageRow> = emptyList<RawStorageRow>().iterator()
    private var afterKey: ByteArray? = null
    private var exhausted = false

    fun next(): RawStorageRow? {
        if (!page.hasNext()) {
            if (exhausted) return null
            val rows = readRawStoragePage(tc, Range(afterKey?.plus(byteArrayOf(0)) ?: range.begin, range.end), rowsPerTransaction, bytesPerTransaction)
            if (rows.isEmpty()) {
                exhausted = true
                return null
            }
            afterKey = rows.last().key
            page = rows.iterator()
        }
        return page.next()
    }
}

private fun readRawStoragePage(
    tc: TransactionContext,
    range: Range,
    rowsPerTransaction: Int,
    bytesPerTransaction: Int,
): List<RawStorageRow> = tc.run { tr ->
    val rows = ArrayList<RawStorageRow>(rowsPerTransaction)
    val iterator = tr.getRange(range, rowsPerTransaction, false, StreamingMode.ITERATOR).iterator()
    var bytes = 0
    try {
        while (rows.size < rowsPerTransaction && iterator.hasNext()) {
            val row = iterator.nextBlocking()
            val rowBytes = row.key.size + row.value.size
            // One legal row may exceed the budget; defer subsequent rows.
            if (rows.isNotEmpty() && bytes + rowBytes > bytesPerTransaction) break
            rows += RawStorageRow(row.key.copyOf(), row.value.copyOf())
            bytes += rowBytes
        }
    } finally {
        iterator.cancel()
    }
    rows
}

private fun forEachRawStoragePage(
    tc: TransactionContext,
    range: Range,
    rowsPerTransaction: Int,
    bytesPerTransaction: Int,
    onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
    process: (List<RawStorageRow>) -> Unit,
) {
    var afterKey: ByteArray? = null

    while (true) {
        val page = readRawStoragePage(
            tc, Range(afterKey?.plus(byteArrayOf(0)) ?: range.begin, range.end), rowsPerTransaction, bytesPerTransaction,
        )
        if (page.isEmpty()) break
        onReadTransaction?.invoke(IndexRebuildReadTransaction(
            rows = page.size,
            bytes = page.sumOf { it.key.size + it.value.size },
        ))
        process(page)
        afterKey = page.last().key
    }
}

internal fun countCurrentIndexEntries(
    tc: TransactionContext,
    directories: IsTableDirectories,
    checkActive: () -> Unit,
): Long {
    var count = 0L
    forEachRawStoragePage(
        tc, Range.startsWith(directories.indexPrefix),
        INDEX_REBUILD_ROWS_PER_READ_TRANSACTION, INDEX_REBUILD_BYTES_PER_READ_TRANSACTION, null,
    ) { page ->
        checkActive()
        count += page.size
    }
    return count
}

internal fun verifyPrimaryCreationMetadata(
    tc: TransactionContext,
    directories: IsTableDirectories,
    keySize: Int,
    checkActive: () -> Unit,
    useRetainedHistory: Boolean = true,
    historyCutoff: ULong? = null,
) {
    // Current table heads hold the latest version. Historical heads hold creation versions.
    val history = (directories as? HistoricTableDirectories).takeIf { useRetainedHistory }
    val prefix = history?.historicTablePrefix ?: directories.tablePrefix
    val ownerEnd = prefix.size + keySize
    var previousOwner: ByteArray? = null
    fun matches(creation: ULong?, anchor: ULong?) =
        creation != null && anchor != null && if (history != null) creation == anchor else creation <= anchor
    forEachRawStoragePage(
        tc, Range.startsWith(prefix),
        INDEX_REBUILD_ROWS_PER_READ_TRANSACTION, INDEX_REBUILD_BYTES_PER_READ_TRANSACTION, null,
    ) { page ->
        checkActive()
        val owners = buildList {
            for (row in page) {
                if (row.key.size < ownerEnd) continue
                val previous = previousOwner
                if (previous != null && row.key.matchesRangePart(prefix.size, previous)) continue
                val owner = row.key.copyOfRange(prefix.size, ownerEnd)
                previousOwner = owner
                add(owner to row)
            }
        }
        if (owners.isEmpty()) return@forEachRawStoragePage
        tc.run { tr ->
            val creationVersions = owners.map { (key, _) ->
                tr.get(packKey(directories.keysPrefix, key))
            }
            for ((index, evidence) in owners.withIndex()) {
                val (key, row) = evidence
                val creation = creationVersions[index].awaitResult()?.readHLCTimestampIfExact()
                val isAnchor = row.key.size == ownerEnd
                if (isAnchor && matches(creation, row.value.readHLCTimestampIfExact())) continue
                // The page and this check may span snapshots. Resolve a
                // changed or deleted anchor in the same snapshot as its current key and retained data.
                val anchor = tr.get(packKey(prefix, key)).awaitResult()
                if (anchor == null && (isAnchor || tr.get(row.key).awaitResult() == null)) continue
                if (!matches(creation, anchor?.readHLCTimestampIfExact())) {
                    throw StorageException("Primary table has missing or inconsistent creation metadata for ${Bytes(key)}")
                }
            }
        }
    }
    if (historyCutoff != null && history != null) {
        val keysPrefix = directories.keysPrefix
        forEachRawStoragePage(
            tc, Range.startsWith(keysPrefix),
            INDEX_REBUILD_ROWS_PER_READ_TRANSACTION, INDEX_REBUILD_BYTES_PER_READ_TRANSACTION, null,
        ) { page ->
            checkActive()
            val keys = page.filter { it.key.size == keysPrefix.size + keySize &&
                it.value.readHLCTimestampIfExact()?.let { creation -> creation <= historyCutoff } == true }
            if (keys.isEmpty()) return@forEachRawStoragePage
            tc.run { tr ->
                val anchors = keys.map { row ->
                    val owner = row.key.copyOfRange(keysPrefix.size, row.key.size)
                    tr.get(packKey(history.historicTablePrefix, owner))
                }
                for ((index, row) in keys.withIndex()) {
                    val retainedCreation = anchors[index].awaitResult()?.readHLCTimestampIfExact()
                    if (retainedCreation == row.value.readHLCTimestampIfExact()) continue
                    val creation = tr.get(row.key).awaitResult()?.readHLCTimestampIfExact() ?: continue
                    if (creation <= historyCutoff && retainedCreation != creation) {
                        val key = Bytes(row.key.copyOfRange(keysPrefix.size, row.key.size))
                        throw StorageException("Primary table has missing or inconsistent retained creation metadata for $key")
                    }
                }
            }
        }
    }
}

internal fun countUnexpectedHistoricalIndexEntries(
    tc: TransactionContext,
    directories: HistoricTableDirectories,
    indexes: List<IsIndexable>,
    keySize: Int,
    decryptValue: DecryptValue?,
    checkActive: () -> Unit,
): Long {
    val prefix = directories.historicIndexPrefix
    val scopes = indexes.map { it.referenceStorageByteArray.bytes to it }
    val rowsPerRead = INDEX_REBUILD_ROWS_PER_READ_TRANSACTION
    val bytesPerRead = INDEX_REBUILD_BYTES_PER_READ_TRANSACTION
    var unexpected = 0L
    forEachRawStoragePage(tc, Range.startsWith(prefix), rowsPerRead, bytesPerRead, null) { page ->
        for (row in page) {
            checkActive()
            val versionOffset = row.key.size - VERSION_BYTE_SIZE
            val separator = versionOffset - 1
            if (separator <= prefix.size || row.key[separator] != 0.toByte() || !row.value.isHistoricIndexMarker()) {
                unexpected++
                continue
            }
            val qualifier = decodeZeroFreeUsing01OrNull(row.key, prefix.size, separator - prefix.size)
            val scope = qualifier?.let { decoded ->
                scopes.firstOrNull { (reference, index) ->
                    decoded.matchesRangePart(0, reference) &&
                        findIndexValueSize(decoded, reference.size, decoded.size, keySize, index.indexPartCount) >= 0
                }
            }
            if (qualifier == null || scope == null) {
                unexpected++
                continue
            }
            val (reference, index) = scope
            val owner = qualifier.copyOfRange(qualifier.size - keySize, qualifier.size)
            val version = row.key.readReversedVersionBytes(versionOffset)
            val deleted = tc.run { transaction ->
                val creation = transaction.get(packKey(directories.keysPrefix, owner)).awaitResult()?.readHLCTimestampIfExact()
                if (creation == null || creation > version) null
                else isSoftDeleted(transaction, directories, version, owner)
            }
            val active = row.value.isEmpty()
            if (deleted == null) {
                unexpected++
            } else if (active || !deleted) {
                val values = RebuildValuesGetter.historical(
                    tc, packKey(directories.historicTablePrefix, owner), owner, directories,
                    version, decryptValue, rowsPerRead, bytesPerRead,
                )
                val indexedValue = qualifier.copyOfRange(reference.size, qualifier.size)
                var expected = false
                index.forEachStorageByteArrayForIndex(values, owner) { value ->
                    if (value.contentEquals(indexedValue)) expected = true
                }
                if (expected != active) unexpected++
            }
        }
    }
    return unexpected
}

private fun decodeValue(
    reference: IsPropertyReferenceForCache<*, *>,
    payload: ByteArray,
    offset: Int,
    length: Int,
): Any? {
    var index = offset
    val definition = (reference.propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition
        ?: reference.propertyDefinition
    return readValue(definition, { payload[index++] }) { offset + length - index }
}

private fun readCurrentLatestVersion(
    tc: TransactionContext,
    recordPrefix: ByteArray,
    onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
): ByteArray? {
    val value = tc.run { transaction -> transaction.get(recordPrefix).awaitResult()?.copyOf() }
    onReadTransaction?.invoke(IndexRebuildReadTransaction(if (value == null) 0 else 1, recordPrefix.size + (value?.size ?: 0)))
    return value?.takeIf { it.readHLCTimestampIfExact() != null }
}

/**
 * Read only the scalar a particular index needs. Collection `Any` references
 * enumerate their raw leaves page by page, so repeated composite evaluation
 * retains only its active branch rather than a record-sized Map or Set.
 */
private class RebuildValuesGetter private constructor(
    private val tc: TransactionContext,
    private val valuePrefix: ByteArray,
    private val keyBytes: ByteArray,
    private val fieldDirs: IsTableDirectories,
    private val historicState: Boolean,
    private val decryptValue: DecryptValue?,
    private val rowsPerTransaction: Int,
    private val bytesPerTransaction: Int,
    private val onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
    private val toVersion: ULong? = null,
) : IsStreamingValuesGetter {
    companion object {
        fun current(
            tc: TransactionContext,
            recordPrefix: ByteArray,
            keyBytes: ByteArray,
            fieldDirs: IsTableDirectories,
            decryptValue: DecryptValue?,
            rowsPerTransaction: Int,
            bytesPerTransaction: Int,
            onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
        ) = RebuildValuesGetter(
            tc, recordPrefix, keyBytes, fieldDirs, false, decryptValue, rowsPerTransaction, bytesPerTransaction, onReadTransaction,
        )

        fun historicState(
            tc: TransactionContext,
            statePrefix: ByteArray,
            keyBytes: ByteArray,
            fieldDirs: IsTableDirectories,
            decryptValue: DecryptValue?,
            rowsPerTransaction: Int,
            bytesPerTransaction: Int,
            onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
        ) = RebuildValuesGetter(
            tc, statePrefix, keyBytes, fieldDirs, true, decryptValue, rowsPerTransaction, bytesPerTransaction, onReadTransaction,
        )

        fun historical(
            tc: TransactionContext,
            recordPrefix: ByteArray,
            keyBytes: ByteArray,
            fieldDirs: IsTableDirectories,
            toVersion: ULong,
            decryptValue: DecryptValue?,
            rowsPerTransaction: Int,
            bytesPerTransaction: Int,
        ) = RebuildValuesGetter(
            tc, recordPrefix, keyBytes, fieldDirs, true, decryptValue, rowsPerTransaction, bytesPerTransaction, null, toVersion,
        )
    }

    override fun <T : Any, D : maryk.core.properties.definitions.IsPropertyDefinition<T>, C : Any> get(
        propertyReference: maryk.core.properties.references.IsPropertyReference<T, D, C>,
    ): T? {
        val stored = readExact(propertyReference.toStorageByteArray()) ?: return null
        return try {
            payload(stored, propertyReference.toStorageByteArray()) { bytes, offset, length ->
                @Suppress("UNCHECKED_CAST")
                decodeValue(propertyReference, bytes, offset, length) as? T
            }
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            // Never repair an index by silently treating an unreadable large value as absent.
            if (stored.isFieldManifest(if (historicState) 0 else VERSION_BYTE_SIZE)) throw error
            null
        }
    }

    override fun streamMapKeys(parent: AnyPropertyReference, emit: (Any) -> Unit): Boolean {
        @Suppress("UNCHECKED_CAST")
        val mapDefinition = parent.unwrappedDefinition() as? IsMapDefinition<Any, Any, IsPropertyContext>
            ?: return false
        val mapParent = parent as? CanContainMapItemReference<*, *, *> ?: return false
        val member = mapDefinition.anyKeyRef(mapParent)
        val matcher = member.toQualifierMatcher()
        forEachQualifierStartingWith(parent.toStorageByteArray()) { qualifier, _ ->
            readFuzzyScalarValue(matcher, member, qualifier, 0, qualifier.size)?.let(emit)
        }
        return true
    }

    override fun streamSetValues(parent: AnyPropertyReference, emit: (Any) -> Unit): Boolean {
        @Suppress("UNCHECKED_CAST")
        val setDefinition = parent.unwrappedDefinition() as? IsSetDefinition<Any, IsPropertyContext>
            ?: return false
        val parentBytes = parent.toStorageByteArray()
        forEachQualifierStartingWith(parentBytes) { qualifier, _ ->
            val value = try {
                var index = parentBytes.size
                val valueLength = initIntByVar { qualifier[index++] }
                @Suppress("UNCHECKED_CAST")
                val definition = setDefinition.valueDefinition
                    as maryk.core.properties.definitions.IsStorageBytesEncodable<Any>
                val value = definition.readStorageBytes(valueLength) { qualifier[index++] }
                value.takeIf { index == qualifier.size }
            } catch (error: Throwable) {
                error.rethrowIfFatal()
                null
            }
            value?.let(emit)
        }
        return true
    }

    fun isDeleted(): Boolean = readExact(byteArrayOf(SOFT_DELETE_INDICATOR))?.let { stored ->
        payload(stored, byteArrayOf(SOFT_DELETE_INDICATOR)) { bytes, offset, length -> length == 1 && decodeStoredSoftDeleteFlag(bytes[offset]) }
    } == true

    private fun readExact(qualifier: ByteArray): ByteArray? {
        if (toVersion != null) {
            val prefix = packKey(valuePrefix, encodeZeroFreeUsing01(qualifier))
            return tc.run { transaction ->
                transaction.firstHistoricEntry(prefix, toVersion)?.value?.takeUnless { it.isHistoricDeleteMarker() }
            }
        }
        val key = if (historicState) {
            packKey(valuePrefix, encodeZeroFreeUsing01(qualifier))
        } else {
            packKey(valuePrefix, qualifier)
        }
        val value = tc.run { transaction -> transaction.get(key).awaitResult()?.copyOf() }
        onReadTransaction?.invoke(IndexRebuildReadTransaction(if (value == null) 0 else 1, key.size + (value?.size ?: 0)))
        return value
    }

    private fun forEachQualifierStartingWith(
        qualifierPrefix: ByteArray,
        process: (ByteArray, ByteArray) -> Unit,
    ) {
        val keyPrefix = if (historicState) {
            packKey(valuePrefix, encodeZeroFreeUsing01(qualifierPrefix))
        } else {
            packKey(valuePrefix, qualifierPrefix)
        }
        var settledQualifier: ByteArray? = null
        forEachRawStoragePage(
            tc, Range.startsWith(keyPrefix), rowsPerTransaction, bytesPerTransaction, onReadTransaction,
        ) { page ->
            page.forEach { row ->
                val qualifier = if (toVersion != null) {
                    val versionOffset = row.key.size - VERSION_BYTE_SIZE
                    val separator = versionOffset - 1
                    if (separator <= valuePrefix.size || row.key[separator] != 0.toByte() ||
                        row.key.readReversedVersionBytes(versionOffset) > toVersion) return@forEach
                    val decoded = decodeZeroFreeUsing01OrNull(row.key, valuePrefix.size, separator - valuePrefix.size)
                        ?: return@forEach
                    if (decoded.contentEquals(settledQualifier)) return@forEach
                    settledQualifier = decoded
                    if (row.value.isHistoricDeleteMarker()) return@forEach
                    decoded
                } else if (historicState) {
                    decodeZeroFreeUsing01OrNull(row.key, valuePrefix.size, row.key.size - valuePrefix.size)
                        ?: return@forEach
                } else {
                    row.key.copyOfRange(valuePrefix.size, row.key.size)
                }
                if (qualifier.matchesRangePart(0, qualifierPrefix)) {
                    process(qualifier, row.value)
                }
            }
        }
    }

    private inline fun <T> payload(stored: ByteArray, qualifier: ByteArray, process: (ByteArray, Int, Int) -> T): T {
        val offset = if (historicState) 0 else VERSION_BYTE_SIZE
        val expanded = if (stored.isFieldManifest(offset)) {
            tc.run { tr -> tr.expandField(fieldDirs, keyBytes, qualifier, stored, offset) }
        } else stored
        return if (historicState) {
            val payload = decryptValue?.invoke(fieldDirs.modelId, expanded, 0, expanded.size, keyBytes, qualifier) ?: expanded
            process(payload, 0, payload.size)
        } else {
            expanded.withCurrentPayload(decryptValue, fieldDirs.modelId, keyBytes, qualifier, process)
        }
    }
}

private fun AnyPropertyReference.unwrappedDefinition() =
    (propertyDefinition as? IsDefinitionWrapper<*, *, *, *>)?.definition ?: propertyDefinition

private fun RebuildSnapshot.forEachIndexValue(
    indexable: IsIndexable,
    keyBytes: ByteArray,
    emit: (ByteArray) -> Unit,
) {
    indexable.forEachStorageByteArrayForIndex(values, keyBytes, emit)
}

private fun transposeHistoricRowsToScratch(
    tc: TransactionContext,
    tableDirectories: HistoricTableDirectories,
    keyBytes: ByteArray,
    rowsPerTransaction: Int,
    bytesPerTransaction: Int,
    scratchPrefix: ByteArray,
    verifyRebuildOwner: ((Transaction) -> Unit)?,
    onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
) {
    val historicPrefix = packKey(tableDirectories.historicTablePrefix, keyBytes)
    val eventPrefix = scratchEventPrefix(scratchPrefix, keyBytes)
    forEachRawStoragePage(
        tc, Range.startsWith(historicPrefix), rowsPerTransaction, bytesPerTransaction, onReadTransaction,
    ) { page ->
        tc.run { transaction ->
            verifyRebuildOwner?.invoke(transaction)
            page.forEach { row ->
                val qualifierBytes = row.key.copyOfRange(historicPrefix.size, row.key.size)
                if (qualifierBytes.size <= VERSION_BYTE_SIZE + 1) return@forEach
                val versionOffset = qualifierBytes.size - VERSION_BYTE_SIZE
                val separator = versionOffset - 1
                if (qualifierBytes[separator] != 0.toByte()) return@forEach
                val qualifier = decodeZeroFreeUsing01OrNull(qualifierBytes, 0, separator) ?: return@forEach
                val version = HLC.toStorageBytes(HLC(qualifierBytes.readReversedVersionBytes(versionOffset)))
                transaction.set(
                    packKey(eventPrefix, version, encodeZeroFreeUsing01(qualifier)),
                    row.value,
                )
            }
        }
    }
}

private fun replayHistoricIndexThroughScratch(
    tc: TransactionContext,
    indexable: IsIndexable,
    indexReference: ByteArray,
    keyBytes: ByteArray,
    fieldDirs: IsTableDirectories,
    rowsPerTransaction: Int,
    bytesPerTransaction: Int,
    decryptValue: DecryptValue?,
    scratchPrefix: ByteArray,
    mutationSink: IndexMutationSink,
    verifyRebuildOwner: ((Transaction) -> Unit)?,
    onReadTransaction: ((IndexRebuildReadTransaction) -> Unit)?,
    scratchMutationsPerTransaction: Int,
    scratchBytesPerTransaction: Int,
    verify: Boolean,
) {
    val eventPrefix = scratchEventPrefix(scratchPrefix, keyBytes)
    val statePrefix = scratchStatePrefix(scratchPrefix, indexReference, keyBytes)
    val outputPrefixes = arrayOf(
        scratchOutputPrefix(scratchPrefix, 0, indexReference, keyBytes),
        scratchOutputPrefix(scratchPrefix, 1, indexReference, keyBytes),
    )
    var previousOutput = 0
    var currentVersion: ByteArray? = null
    var previousDeleted = false

    // Flush each version's state before deriving its index entries. Budgets also bound
    // large versions without changing the order of version materialization.
    val pendingState = mutableListOf<RawStorageRow>()
    var pendingStateBytes = 0
    fun flushState() {
        if (pendingState.isEmpty()) return
        tc.run { transaction ->
            verifyRebuildOwner?.invoke(transaction)
            pendingState.forEach { row ->
                if (row.value.isHistoricDeleteMarker()) transaction.clear(row.key)
                else transaction.set(row.key, row.value)
            }
        }
        pendingState.clear()
        pendingStateBytes = 0
    }

    fun flushVersion(version: ByteArray) {
        flushState()
        val values = RebuildValuesGetter.historicState(
            tc, statePrefix, keyBytes, fieldDirs, decryptValue, rowsPerTransaction, bytesPerTransaction, onReadTransaction,
        )
        val snapshot = RebuildSnapshot(values, values.isDeleted())
        val nextOutput = 1 - previousOutput
        val outputPrefix = outputPrefixes[nextOutput]
        tc.run { transaction ->
            verifyRebuildOwner?.invoke(transaction)
            transaction.clear(Range.startsWith(outputPrefix))
        }
        val outputSink = ScratchOutputSink(
            tc, outputPrefix, scratchMutationsPerTransaction, scratchBytesPerTransaction, verifyRebuildOwner,
        )
        // Writers may retain valid historical index entries while a record is hidden.
        // Keep those values in the audit so moves while hidden still retire the old entries.
        if (verify || !snapshot.isDeleted) {
            snapshot.forEachIndexValue(indexable, keyBytes, outputSink::add)
        }
        outputSink.flush()
        diffScratchOutputs(
            tc, outputPrefixes[previousOutput], outputPrefix, indexReference,
            version, mutationSink, rowsPerTransaction, bytesPerTransaction,
            activateValues = !snapshot.isDeleted,
            reactivateUnchangedValues = verify && previousDeleted && !snapshot.isDeleted,
            checkEffectiveRetirement = verify && (previousDeleted || snapshot.isDeleted),
        )
        previousOutput = nextOutput
        previousDeleted = snapshot.isDeleted
    }

    forEachRawStoragePage(
        tc, Range.startsWith(eventPrefix), rowsPerTransaction, bytesPerTransaction, onReadTransaction,
    ) { page ->
        page.forEach { row ->
            val versionOffset = eventPrefix.size
            val version = row.key.copyOfRange(versionOffset, versionOffset + VERSION_BYTE_SIZE)
            if (currentVersion != null && !currentVersion!!.contentEquals(version)) {
                flushVersion(currentVersion!!)
            }
            currentVersion = version
            val encodedQualifier = row.key.copyOfRange(versionOffset + VERSION_BYTE_SIZE, row.key.size)
            val qualifier = decodeZeroFreeUsing01OrNull(encodedQualifier) ?: return@forEach
            val stateKey = packKey(statePrefix, encodeZeroFreeUsing01(qualifier))
            val stateBytes = stateKey.size + row.value.size
            if (pendingState.isNotEmpty() && (
                pendingState.size >= scratchMutationsPerTransaction ||
                pendingStateBytes.toLong() + stateBytes > scratchBytesPerTransaction
            )) flushState()
            pendingState += RawStorageRow(stateKey, row.value)
            pendingStateBytes += stateBytes
        }
    }
    currentVersion?.let(::flushVersion)
}

private class ScratchOutputSink(
    private val tc: TransactionContext,
    private val outputPrefix: ByteArray,
    private val mutationsPerTransaction: Int,
    private val byteBudget: Int,
    private val verifyRebuildOwner: ((Transaction) -> Unit)?,
) {
    private val pending = mutableListOf<ByteArray>()
    private var pendingBytes = 0

    fun add(value: ByteArray) {
        if (pending.isNotEmpty() && (pending.size >= mutationsPerTransaction || pendingBytes + value.size > byteBudget)) flush()
        pending += value.copyOf()
        pendingBytes += value.size
    }

    fun flush() {
        if (pending.isEmpty()) return
        tc.run { transaction ->
            verifyRebuildOwner?.invoke(transaction)
            pending.forEach { value -> transaction.set(packKey(outputPrefix, encodeZeroFreeUsing01(value)), EMPTY_BYTEARRAY) }
        }
        pending.clear()
        pendingBytes = 0
    }
}

private fun diffScratchOutputs(
    tc: TransactionContext,
    previousPrefix: ByteArray,
    currentPrefix: ByteArray,
    indexReference: ByteArray,
    version: ByteArray,
    sink: IndexMutationSink,
    rowsPerTransaction: Int,
    bytesPerTransaction: Int,
    activateValues: Boolean,
    reactivateUnchangedValues: Boolean,
    checkEffectiveRetirement: Boolean,
) {
    val previousCursor = RebuildRangeCursor(tc, previousPrefix, rowsPerTransaction, bytesPerTransaction)
    val currentCursor = RebuildRangeCursor(tc, currentPrefix, rowsPerTransaction, bytesPerTransaction)
    fun activate(row: RawStorageRow) {
        if (activateValues) {
            sink.add(IndexMutation.Historic(indexReference, decodeScratchOutput(currentPrefix, row), version, EMPTY_BYTEARRAY))
        }
    }
    fun retire(row: RawStorageRow) {
        sink.add(IndexMutation.Historic(
            indexReference, decodeScratchOutput(previousPrefix, row), version, HISTORIC_REMOVAL_MARKER,
            checkEffectiveRetirement = checkEffectiveRetirement,
        ))
    }
    var previous: RawStorageRow? = null
    var current: RawStorageRow? = null
    while (true) {
        if (previous == null) previous = previousCursor.next()
        if (current == null) current = currentCursor.next()
        val old = previous
        val next = current
        if (old == null && next == null) return
        when {
            old == null -> {
                activate(next!!)
                current = null
            }
            next == null -> {
                retire(old)
                previous = null
            }
            compareUnsigned(old.key, previousPrefix.size, next.key, currentPrefix.size) < 0 -> {
                retire(old)
                previous = null
            }
            compareUnsigned(old.key, previousPrefix.size, next.key, currentPrefix.size) > 0 -> {
                activate(next)
                current = null
            }
            else -> {
                if (reactivateUnchangedValues) activate(next)
                previous = null
                current = null
            }
        }
    }
}

private fun decodeScratchOutput(prefix: ByteArray, row: RawStorageRow): ByteArray =
    decodeZeroFreeUsing01OrNull(row.key, prefix.size, row.key.size - prefix.size)
        ?: error("Invalid index rebuild scratch output")

private fun compareUnsigned(first: ByteArray, firstOffset: Int, second: ByteArray, secondOffset: Int): Int {
    var firstIndex = firstOffset
    var secondIndex = secondOffset
    while (firstIndex < first.size && secondIndex < second.size) {
        val comparison = first[firstIndex++].toUByte().compareTo(second[secondIndex++].toUByte())
        if (comparison != 0) return comparison
    }
    return (first.size - firstIndex).compareTo(second.size - secondIndex)
}

private fun scratchEventPrefix(scratchPrefix: ByteArray, keyBytes: ByteArray) =
    packKey(scratchPrefix, scratchEventsMarker, encodeZeroFreeUsing01(keyBytes), byteArrayOf(0))

private fun scratchStatePrefix(scratchPrefix: ByteArray, indexReference: ByteArray, keyBytes: ByteArray) =
    packKey(
        scratchPrefix, scratchStateMarker, encodeZeroFreeUsing01(indexReference), byteArrayOf(0),
        encodeZeroFreeUsing01(keyBytes), byteArrayOf(0),
    )

private fun scratchOutputPrefix(scratchPrefix: ByteArray, slot: Int, indexReference: ByteArray, keyBytes: ByteArray) =
    packKey(
        scratchPrefix, scratchOutputMarker, byteArrayOf(slot.toByte()),
        encodeZeroFreeUsing01(indexReference), byteArrayOf(0),
        encodeZeroFreeUsing01(keyBytes), byteArrayOf(0),
    )

private class IndexMutationSink(
    private val tc: TransactionContext,
    private val tableDirectories: IsTableDirectories,
    private val mutationsPerTransaction: Int,
    private val byteBudget: Int,
    private val verifyRebuildOwner: ((Transaction) -> Unit)?,
    private val onWriteTransaction: ((IndexRebuildWriteTransaction) -> Unit)?,
    private val verify: Boolean,
    private val onVerificationBatch: ((Int, Int, Int) -> Unit)?,
) {
    private val pending = mutableListOf<IndexMutation>()
    private var pendingBytes = 0
    private var transactions = 0

    fun add(mutation: IndexMutation) {
        val mutationBytes = mutation.estimatedSize()
        if (pending.isNotEmpty() && (pending.size >= mutationsPerTransaction || pendingBytes + mutationBytes > byteBudget)) {
            flush()
        }
        pending += mutation
        pendingBytes += mutationBytes
    }

    fun flush(): Int {
        if (pending.isEmpty()) return transactions
        val verification = tc.run { transaction ->
            verifyRebuildOwner?.invoke(transaction)
            if (!verify) {
                pending.forEach { mutation -> transaction.writeIndexMutation(tableDirectories, mutation) }
                null
            } else {
                val reads = pending.map { mutation ->
                    if (mutation is IndexMutation.Historic && mutation.checkEffectiveRetirement) null
                    else transaction.get(mutation.storageKey(tableDirectories))
                }
                var presentCurrent = 0
                var current = 0
                var historical = 0
                pending.forEachIndexed { index, mutation ->
                    val stored = reads[index]?.awaitResult()
                    when (mutation) {
                        is IndexMutation.Current -> {
                            if (stored != null) presentCurrent++
                            if (stored?.readHLCTimestampIfExact() != null) return@forEachIndexed
                            current++
                        }
                        is IndexMutation.Historic -> {
                            if (mutation.checkEffectiveRetirement) {
                                // A rebuild can retire the value at the start of the hidden interval.
                                val directories = tableDirectories as HistoricTableDirectories
                                val prefix = packKey(directories.historicIndexPrefix,
                                    encodeZeroFreeUsing01(mutation.indexReference, mutation.valueAndKey))
                                val entry = transaction.firstHistoricEntry(prefix, mutation.version.readVersionBytes()) {
                                    it.value.isHistoricIndexMarker()
                                }
                                if (entry?.value?.isEmpty() != true) return@forEachIndexed
                            } else if (stored != null && stored.contentEquals(mutation.marker)) return@forEachIndexed
                            historical++
                        }
                    }
                }
                Triple(presentCurrent, current, historical)
            }
        }
        verification?.let { (present, current, historic) -> onVerificationBatch?.invoke(present, current, historic) }
        if (!verify) {
            onWriteTransaction?.invoke(IndexRebuildWriteTransaction(pending.size, pendingBytes))
            transactions++
        }
        pending.clear()
        pendingBytes = 0
        return transactions
    }
}

private fun IndexMutation.estimatedSize() = when (this) {
    is IndexMutation.Current -> indexReference.size + valueAndKey.size + version.size
    is IndexMutation.Historic -> indexReference.size + valueAndKey.size + version.size + marker.size
}

private fun IndexMutation.storageKey(tableDirectories: IsTableDirectories): ByteArray = when (this) {
    is IndexMutation.Current -> packKey(tableDirectories.indexPrefix, indexReference, valueAndKey)
    is IndexMutation.Historic -> packVersionedKey(
        (tableDirectories as HistoricTableDirectories).historicIndexPrefix,
        encodeZeroFreeUsing01(indexReference, valueAndKey),
        version = version,
    )
}

private fun Transaction.writeIndexMutation(tableDirectories: IsTableDirectories, mutation: IndexMutation) = when (mutation) {
    is IndexMutation.Current -> set(
        packKey(tableDirectories.indexPrefix, mutation.indexReference, mutation.valueAndKey),
        mutation.version,
    )
    is IndexMutation.Historic -> writeHistoricIndex(
        this,
        tableDirectories,
        mutation.indexReference,
        mutation.valueAndKey,
        mutation.version,
        mutation.marker,
    )
}

private fun Transaction.clearIndexMutation(tableDirectories: IsTableDirectories, mutation: IndexMutation) = when (mutation) {
    is IndexMutation.Current -> clear(packKey(tableDirectories.indexPrefix, mutation.indexReference, mutation.valueAndKey))
    is IndexMutation.Historic -> if (tableDirectories is HistoricTableDirectories) {
        val encodedQualifier = encodeZeroFreeUsing01(mutation.indexReference, mutation.valueAndKey)
        clear(packVersionedKey(tableDirectories.historicIndexPrefix, encodedQualifier, version = mutation.version))
    } else Unit
}
