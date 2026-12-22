package maryk.datastore.shared

/** Logical storage in the transaction receipt namespace, before physical engine compression.
 * Protected values are counted separately without opening them. Opaque legacy receipts
 * are included in [receiptCount]. Keys for clock floors and remote origins are separate.
 */
data class ReceiptStorageStatistics(
    val receiptCount: Long = 0,
    val compactCount: Long = 0,
    val protectedCount: Long = 0,
    val entryCount: Long = 0,
    val keyBytes: Long = 0,
    val valueBytes: Long = 0,
) {
    val totalBytes: Long get() = keyBytes + valueBytes

    /** For stores with manifests and chunks, only the first payload chunk starts a receipt. */
    fun withEntry(keySize: Int, bytes: ByteArray, startsReceipt: Boolean = true): ReceiptStorageStatistics {
        val format = if (startsReceipt) transactionReceiptVersion(bytes) else null
        return ReceiptStorageStatistics(
            receiptCount + if (startsReceipt) 1 else 0,
            compactCount + if (format == CompactReceiptVersion) 1 else 0,
            protectedCount + if (startsReceipt && isProtectedTransactionReceipt(bytes)) 1 else 0,
            entryCount + 1, keyBytes + keySize, valueBytes + bytes.size,
        )
    }
}

/** Local diagnostic. Persistent stores page the retained namespace on demand.
 * Quiesce writers for a consistent total. No IDs, fingerprints or values are returned.
 */
interface ReceiptStorageStatisticsSource {
    suspend fun receiptStorageStatistics(): ReceiptStorageStatistics
}

/** Returns null for a remote client or an adapter without a local statistics source. */
suspend fun IsDataStore.receiptStorageStatistics(): ReceiptStorageStatistics? =
    (this as? ReceiptStorageStatisticsSource)?.receiptStorageStatistics()
