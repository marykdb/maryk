package maryk.datastore.shared

/**
 * Checks secondary index membership against primary records and retained history.
 * The check also reports unexpected stored entries, including historical
 * markers that disagree with the primary record at the marker's revision.
 * Historical findings include missing activations, required removals and, in
 * IndexedDB, missing cleanup rows.
 * Counts describe gaps before repair. Repair rebuilds the model's secondary indexes
 * when the check finds gaps. Unique indexes and update-history indexes are separate.
 */
interface SecondaryIndexMaintenance {
    suspend fun verifySecondaryIndexes(dataModelId: UInt): SecondaryIndexCheck
    suspend fun repairSecondaryIndexes(dataModelId: UInt): SecondaryIndexCheck
}

data class SecondaryIndexCheck(
    val missingCurrentEntries: Long,
    val missingHistoricalEntries: Long,
    val unexpectedCurrentEntries: Long,
    val unexpectedHistoricalEntries: Long,
) {
    constructor(missingCurrentEntries: Long, missingHistoricalEntries: Long) :
        this(missingCurrentEntries, missingHistoricalEntries, 0, 0)

    constructor(missingCurrentEntries: Long, missingHistoricalEntries: Long, unexpectedCurrentEntries: Long) :
        this(missingCurrentEntries, missingHistoricalEntries, unexpectedCurrentEntries, 0)

    val isComplete: Boolean get() =
        missingCurrentEntries == 0L && missingHistoricalEntries == 0L &&
            unexpectedCurrentEntries == 0L && unexpectedHistoricalEntries == 0L
}
