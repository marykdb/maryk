package maryk.datastore.indexeddb

import kotlin.uuid.Uuid

/** Native adapters atomically stamp every change to guarded schema metadata. */
internal interface SchemaRevisionAwareIndexedDbStore

/** Return the schema revision followed by record heads from one native read transaction. */
internal interface IndexedDbSchemaReadStore : SchemaRevisionAwareIndexedDbStore {
    suspend fun getRecordsWithSchemaRevision(storeName: String, keys: List<ByteArray>): List<ByteArray?>

    /** Transform the revision first, then each head in the same native read view. */
    suspend fun <T> mapRecordsWithSchemaRevision(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        getRecordsWithSchemaRevision(storeName, keys).mapIndexed(transform)
}

internal data class IndexedDbSchemaRangeRead(val revision: ByteArray?, val row: Pair<ByteArray, ByteArray>?)

/** Read the first row and schema revision together for a single historical point lookup. */
internal interface IndexedDbSchemaRangeReadStore : SchemaRevisionAwareIndexedDbStore {
    suspend fun getFirstRowWithSchemaRevision(store: String, start: ByteArray, endExclusive: ByteArray?): IndexedDbSchemaRangeRead
}

internal class IndexedDbHistoryPageQuery(
    val modelId: UInt,
    val snapshotStart: ByteArray,
    val snapshotEnd: ByteArray?,
    val changesStart: ByteArray,
    val changesEnd: ByteArray,
    val limit: Int,
    val indexKey: ByteArray? = null,
)

internal class IndexedDbPreparedHistoryPage(
    val schemaRevision: ByteArray?,
    val dataRevision: ByteArray?,
    val anchor: Pair<ByteArray, ByteArray>?,
    val changes: List<Pair<ByteArray, ByteArray>>,
    /** Present only when the bounded query covered the entire snapshot range. */
    val completeSnapshotKeys: List<ByteArray>?,
    val indexedCopies: List<ByteArray?>? = null,
)

/** Snapshot the initial history page with its opening revisions when the browser can bulk-read in reverse. */
internal interface IndexedDbHistoryPageReadStore {
    suspend fun prepareHistoryPage(query: IndexedDbHistoryPageQuery): IndexedDbPreparedHistoryPage?
}

/** Native read of one bounded log range and the corresponding index copies. */
internal interface IndexedDbHistoryLogEvidenceStore {
    suspend fun readShortHistoryLogWindows(
        modelId: UInt, keys: List<ByteArray>, starts: List<ByteArray>, ends: List<ByteArray>,
    ): List<IndexedDbHistoryLogEvidence?>?

    suspend fun readHistoryLogEvidence(
        modelId: UInt, recordKey: ByteArray, start: ByteArray, end: ByteArray, includeEnd: Boolean, limit: Int,
    ): IndexedDbHistoryLogEvidence?
}

internal class IndexedDbHistoryLogEvidence(
    val rows: List<Pair<ByteArray, ByteArray>>,
    /** Null when the source window is beyond the speculative byte bound. */
    val copies: List<ByteArray?>?,
)

internal interface IndexedDbBackupSnapshotReadStore {
    suspend fun readBackupSnapshotPair(
        modelId: UInt, creationKey: ByteArray, recordKey: ByteArray,
    ): List<ByteArray?>
}

internal val SchemaRevisionMetadataKey = "maryk.schema/revision".encodeToByteArray()

internal fun IndexedDbWriteOperation.changesSchemaMetadata(): Boolean =
    storeName == "meta" && isSchemaMetadataKey(key)

internal suspend fun IndexedDbByteStore.withSchemaRevision(
    operations: List<IndexedDbWriteOperation>,
): List<IndexedDbWriteOperation> {
    // The caller holds its fenced writer lease. Compare before adding a stamp so
    // opening another context with identical definitions does not invalidate it.
    for (operation in operations) {
        if (!operation.changesSchemaMetadata()) continue
        val previous = get("meta", operation.key)
        val next = (operation as? IndexedDbWriteOperation.Put)?.value
        if (!previous.contentEquals(next)) {
            return operations + IndexedDbWriteOperation.Put(
                "meta", SchemaRevisionMetadataKey, Uuid.random().toByteArray(),
            )
        }
    }
    return operations
}
