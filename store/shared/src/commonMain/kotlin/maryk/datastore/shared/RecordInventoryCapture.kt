package maryk.datastore.shared

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.extensions.bytes.writeBytes
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.scan
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.ValuesResponse
import kotlin.uuid.Uuid

/** Capture model scans sequentially into private output and verify their inventory before returning. */
suspend fun IsDataStore.withVerifiedRecordInventory(capture: suspend RecordInventoryCapture.() -> Unit) {
    val inventory = RecordInventoryCapture(this, readInventoryRevision())
    inventory.capture()
    inventory.verify()
    currentCoroutineContext().ensureActive()
}

/** Recheck exported record content when the reads could span a transaction revision. */
suspend fun IsDataStore.readVerifiedExportRecord(read: suspend () -> ByteArray): ByteArray {
    val opening = readInventoryRevision()
    val exported = read()
    val afterRead = readInventoryRevision()
    if (opening != null && opening == afterRead) return exported

    // The encoder may reuse the same scratch buffer on its next invocation.
    val captured = exported.copyOf()
    if (!captured.contentEquals(read())) {
        throw RequestException("Datastore record changed during capture; retry the export")
    }
    if (afterRead != null && readInventoryRevision() != afterRead) {
        throw RequestException("Datastore changed while verifying the capture; retry the export")
    }
    return captured
}

/** Both backup scans traverse primary keys. A cursor beyond the last returned key would
 * silently skip records, even if a second pass returned exactly the same pages. */
internal fun ScanRequest<IsRootDataModel>.verifyBackupPage(page: ValuesResponse<IsRootDataModel>) {
    if (page.dataModel != dataModel || page.values.size.toUInt() > limit) {
        throw RequestException("Backup scan returned an unexpected model or page size")
    }
    if (page.nextCursor != null) {
        val last = page.values.lastOrNull() ?: throw RequestException("Backup scan returned an empty continuation page")
        if (page.nextCursor != createCursor(last.key, null)) {
            throw RequestException("Backup scan cursor does not continue from the last returned key")
        }
    }
    val cutoff = toVersion
    for (record in page.values) {
        if (record.values.dataModel.Meta.name != dataModel.Meta.name ||
            record.firstVersion > record.lastVersion || record.lastVersion >= FIRST_UNSAFE_UPDATE_VERSION ||
            (cutoff != null && record.lastVersion > cutoff) || (filterSoftDeleted && record.isDeleted)
        ) throw RequestException("Backup scan returned a record outside the requested model, version or deletion filter")
    }
}

class RecordInventoryCapture internal constructor(private val store: IsDataStore, private val initialRevision: Bytes?) {
    private data class Scan(
        val model: IsRootDataModel,
        val toVersion: ULong?,
        val batchSize: UInt,
        val filterSoftDeleted: Boolean,
    )

    private data class Inventory(val cutoff: ULong?, val captured: Bytes, val recheck: suspend () -> Bytes)

    private val inventories = mutableListOf<Inventory>()
    private val coverageChecks = mutableListOf<suspend () -> Unit>()

    /** Require an opening transaction revision when a capture has no authoritative historical cutoff. */
    fun requireTransactionRevision() {
        if (initialRevision == null) {
            throw RequestException("Datastore does not provide a transaction revision for the export")
        }
    }

    /** Check evidence outside the scan and repeat it if the capture must be reverified. */
    suspend fun verifyHistoryCoverage(model: IsRootDataModel, cutoff: ULong) {
        val source = (store as? HistoryBackupCoverage)?.takeIf { it.supportsHistoryBackupCoverage } ?: return
        val check: suspend () -> Unit = { source.verifyHistoryBackupCoverage(model, cutoff) }
        check()
        coverageChecks += check
    }

    /** Stream a model in primary key order and include its records in the final verification. */
    suspend fun scan(
        model: IsRootDataModel,
        toVersion: ULong?,
        batchSize: UInt,
        filterSoftDeleted: Boolean,
        select: RootPropRefGraph<IsRootDataModel>? = null,
        consume: suspend (List<ValuesWithMetaData<IsRootDataModel>>) -> Unit,
    ) {
        require(batchSize > 0u) { "Record inventory batch size must be at least 1" }
        val scan = Scan(model, toVersion, batchSize, filterSoftDeleted)
        val digest = readInventory(scan, select, { it }, consume = consume)
        inventories += Inventory(toVersion, digest) {
            readInventory(scan, model.graph { emptyList() }, { it }) {}
        }
    }

    /** Bind each exported record's encoded content to the inventory recheck. */
    suspend fun <T> scanWithEvidence(
        model: IsRootDataModel,
        toVersion: ULong?,
        batchSize: UInt,
        filterSoftDeleted: Boolean,
        select: RootPropRefGraph<IsRootDataModel>? = null,
        materialize: suspend (ValuesWithMetaData<IsRootDataModel>) -> T,
        encodeEvidence: suspend (T) -> ByteArray,
        consumeRecord: (suspend (T) -> Unit)? = null,
        consume: (suspend (List<T>) -> Unit)? = null,
    ) {
        require(batchSize > 0u) { "Record inventory batch size must be at least 1" }
        val scan = Scan(model, toVersion, batchSize, filterSoftDeleted)
        val digest = readInventory(scan, select, materialize, encodeEvidence, consumeRecord, consume)
        inventories += Inventory(toVersion, digest) { readInventory(scan, select, materialize, encodeEvidence) }
    }

    internal suspend fun verify() {
        if (inventories.isEmpty() && coverageChecks.isEmpty()) return
        val afterCapture = store.readInventoryRevision()
        if (initialRevision != null && initialRevision == afterCapture) return
        if (initialRevision != null && inventories.any { it.cutoff == null }) {
            // A restored lifetime can reuse the same key and logical revisions.
            throw RequestException("Datastore records changed during capture; retry the export")
        }
        for (inventory in inventories) {
            if (inventory.recheck() != inventory.captured) {
                throw RequestException("Datastore records changed during capture; retry the export")
            }
        }
        // Matching scans can both omit a record whose directory entry was lost.
        for (check in coverageChecks) check()
        if (afterCapture != null && store.readInventoryRevision() != afterCapture) {
            throw RequestException("Datastore changed while verifying the capture; retry the export")
        }
    }

    /** Hash the ordered identities and revisions in fixed-sized blocks. */
    private suspend fun <T> readInventory(
        scan: Scan,
        select: RootPropRefGraph<IsRootDataModel>?,
        materialize: suspend (ValuesWithMetaData<IsRootDataModel>) -> T,
        encodeEvidence: (suspend (T) -> ByteArray)? = null,
        consumeRecord: (suspend (T) -> Unit)? = null,
        consume: (suspend (List<T>) -> Unit)? = null,
    ): Bytes {
        val hasher = CryptographyProvider.Default.get(SHA256).hasher()
        val digestSize = 32
        val recordSize = scan.model.Meta.keyByteSize + 2 * ULong.SIZE_BYTES + 1 +
            if (encodeEvidence == null) 0 else digestSize
        val block = ByteArray(digestSize + 128 * recordSize)
        var offset = digestSize
        suspend fun hashBlock() {
            hasher.hash(if (offset == block.size) block else block.copyOf(offset)).copyInto(block)
            offset = digestSize
        }
        var cursor: ScanCursor? = null
        var previous: Key<IsRootDataModel>? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val request = scan.model.scan(
                cursor = cursor,
                limit = scan.batchSize,
                toVersion = scan.toVersion,
                select = select,
                filterSoftDeleted = scan.filterSoftDeleted,
                allowTableScan = true,
            )
            val page = store.execute(request)
            request.verifyBackupPage(page)
            if (page.values.isEmpty()) break
            val materialized = if (consume == null) null else ArrayList<T>(page.values.size)
            for (value in page.values) {
                if (value.key.size != scan.model.Meta.keyByteSize || previous?.let { it >= value.key } == true) {
                    throw RequestException("Capture scan returned invalid, duplicate or unordered keys")
                }
                previous = value.key
                value.key.writeBytes { block[offset++] = it }
                value.firstVersion.writeBytes(writer = { block[offset++] = it })
                value.lastVersion.writeBytes(writer = { block[offset++] = it })
                block[offset++] = if (value.isDeleted) 1 else 0
                val entry = materialize(value)
                materialized?.add(entry)
                if (encodeEvidence != null) {
                    hasher.hash(encodeEvidence(entry)).copyInto(block, offset)
                    offset += digestSize
                }
                if (offset == block.size) hashBlock()
                consumeRecord?.invoke(entry)
            }
            if (materialized != null) consume?.invoke(materialized)
            cursor = page.nextCursor ?: break
        }
        if (offset > digestSize) hashBlock()
        return Bytes(block.copyOf(digestSize))
    }
}

/** Transactional stores can detect writes during capture and verification. */
private suspend fun IsDataStore.readInventoryRevision(): Bytes? {
    if (transactionCapabilities == null) return null
    val response = executeTransaction(TransactionRequest(Uuid.random().toString(), readOnly = true))
    // Only adapters without transaction support use the revision-free fallback.
    // A failed probe on an advertised transactional store leaves the final
    // verification window unguarded, even if a repeated scan happens to match.
    if (response.status != TransactionStatus.Staged || response.revision == null) {
        throw RequestException("Could not verify the datastore revision for export (${response.status}). Retry the capture.")
    }
    return response.revision
}
