@file:Suppress("UnsafeCastFromDynamic")

package maryk.datastore.indexeddb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal actual suspend fun openPlatformIndexedDbByteStore(
    databaseName: String,
    objectStoreNames: Set<String>,
    version: Int,
): IndexedDbByteStore {
    val requiredStoreNames = objectStoreNames + writeLeaseStoreName
    val automatic = version == 1
    var requestedVersion = version.takeUnless { automatic }?.toDouble()
    while (true) {
        val database = try {
            openDatabase(databaseName, requiredStoreNames, requestedVersion)
        } catch (failure: IndexedDbVersionChanged) {
            if (!automatic || requestedVersion == null) throw failure
            // Another caller advanced the version before this request ran.
            requestedVersion = null
            continue
        }
        val existing = readObjectStoreNames(database)
        val missing = requiredStoreNames - existing.toSet()
        if (missing.isEmpty()) {
            return BrowserIndexedDbByteStore(database, databaseName, "maryk-indexeddb:$databaseName",
                existing.filterNot { it == writeLeaseStoreName })
        }
        if (!automatic) {
            database.close()
            throw IllegalStateException(
                "IndexedDB database $databaseName at explicit version $version is missing object stores: " +
                    missing.sorted().joinToString(),
            )
        }
        // Opening an upgrade version can succeed after someone else's upgrade
        // created only their stores. Recheck the version and inventory together.
        requestedVersion = database.version.unsafeCast<Double>() + 1
        database.close()
    }
}

internal actual suspend fun <T> IndexedDbByteStore.withStartupWriteLock(
    block: suspend (IndexedDbByteStore) -> T,
): T = coroutineScope {
    (this@withStartupWriteLock as BrowserIndexedDbByteStore).withStartupWriteLock(block)
}

private suspend fun openDatabase(
    databaseName: String,
    objectStoreNames: Set<String>,
    version: Double?,
): dynamic {
    val request = if (version == null) {
        indexedDB.open(databaseName)
    } else {
        indexedDB.open(databaseName, version)
    }

    request.onupgradeneeded = {
        val database = request.result
        val existingStoreNames = readObjectStoreNames(database).toSet()
        for (storeName in objectStoreNames.sorted()) {
            if (storeName !in existingStoreNames) {
                database.createObjectStore(storeName)
            }
        }
    }

    val database = awaitOpenResult(request).unsafeCast<dynamic>()
    database.onversionchange = { _: dynamic ->
        database.close()
    }
    return database
}

private fun readObjectStoreNames(database: dynamic): List<String> {
    val names = database.objectStoreNames
    return List(names.length.unsafeCast<Int>()) { names.item(it).unsafeCast<String>() }
}

internal actual fun IndexedDbByteStore.dataObjectStoreNames(): List<String> =
    (this as BrowserIndexedDbByteStore).dataStoreNames

private class BrowserIndexedDbByteStore(
    private val database: dynamic,
    private val databaseName: String,
    private val lockName: String,
    val dataStoreNames: List<String>,
) : AtomicIndexedDbByteStore, IndexedDbLifecycleAware, IndexedDbBatchReadStore, IndexedDbKeyReadStore, IndexedDbSchemaReadStore,
    IndexedDbKeyRangeProbe, IndexedDbPairReadStore, IndexedDbJournalPruneReadStore, IndexedDbAddTargetReadStore,
    IndexedDbBatchKeyProbe, IndexedDbSchemaRangeReadStore, IndexedDbHistoryPageReadStore, IndexedDbBackupSnapshotReadStore, IndexedDbHistoryLogEvidenceStore {
    // Startup handlers can call the datastore actor, which runs in a separate coroutine.
    // The store is not exposed to general callers until this startup-only owner is cleared.
    private var startupLeaseOwnerId: String? = null
    private var committedUpdateChannel: dynamic = null
    private val committedUpdateSenderId = createLeaseOwnerId()
    private var closeListener: (() -> Unit)? = null

    init {
        database.onversionchange = { _: dynamic ->
            database.close()
            closeListener?.invoke()
        }
    }

    override fun setCloseListener(listener: (() -> Unit)?) {
        closeListener = listener
    }

    suspend fun <T> withStartupWriteLock(block: suspend (IndexedDbByteStore) -> T): T =
        withBrowserWriteLock(database, databaseName, lockName) { leaseOwnerId ->
            startupLeaseOwnerId = leaseOwnerId
            try {
                withIndexedDbWriteContext(leaseOwnerId, block)
            } finally {
                startupLeaseOwnerId = null
            }
        }

    private suspend fun activeLeaseOwnerId() = currentIndexedDbWriteOwnerId() ?: startupLeaseOwnerId

    override suspend fun <T> transaction(
        storeNames: Set<String>,
        mode: IndexedDbTransactionMode,
        block: suspend (IndexedDbByteStore) -> T,
    ): T {
        if (mode != IndexedDbTransactionMode.READWRITE) return block(this)
        if (activeLeaseOwnerId() != null) return block(this)

        return withBrowserWriteLock(database, databaseName, lockName) { leaseOwnerId ->
            withIndexedDbWriteContext(leaseOwnerId, block)
        }
    }

    override suspend fun getRecordsWithSchemaRevision(storeName: String, keys: List<ByteArray>): List<ByteArray?> =
        readBatchValues(storeName, listOf(SchemaRevisionMetadataKey) + keys, leadingStore = "meta")

    override suspend fun getFirstRowWithSchemaRevision(
        store: String, start: ByteArray, endExclusive: ByteArray?,
    ): IndexedDbSchemaRangeRead = suspendCancellableCoroutine { continuation ->
        val transaction = database.transaction(arrayOf("meta", store), "readonly")
        val schema = transaction.objectStore("meta").get(SchemaRevisionMetadataKey.toIndexedDbKey())
        val request = transaction.objectStore(store).openCursor(createRange(start, true, endExclusive, false))
        var row: Pair<ByteArray, ByteArray>? = null
        continuation.invokeOnCancellation { abortTransaction(transaction) }
        request.onsuccess = { _: dynamic ->
            val cursor = request.result
            if (cursor != null && continuation.isActive) {
                try {
                    row = toByteArrayKey(cursor.key) to toByteArrayValue(cursor.value)
                } catch (error: Throwable) {
                    abortTransaction(transaction)
                    continuation.resumeWithException(error)
                }
            }
        }
        transaction.oncomplete = { _: dynamic ->
            if (continuation.isActive) continuation.resumeWith(runCatching {
                IndexedDbSchemaRangeRead(if (schema.result == null) null else toByteArrayValue(schema.result), row)
            })
        }
        transaction.onabort = { _: dynamic ->
            if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB schema range read aborted"))
        }
    }

    override suspend fun readShortHistoryLogWindows(
        modelId: UInt, keys: List<ByteArray>, starts: List<ByteArray>, ends: List<ByteArray>,
    ): List<IndexedDbHistoryLogEvidence?>? {
        if (!supportsReverseBulkRead()) return null
        val log = "c:$modelId"
        val index = "uh:$modelId"
        return suspendCancellableCoroutine { continuation ->
            val transaction = database.transaction(arrayOf(log,index), "readonly")
            val result = scheduleShortLogWindows(transaction.objectStore(log), transaction.objectStore(index),
                keys.map { it.toIndexedDbKey() }.toTypedArray(), starts.map { it.toIndexedDbKey() }.toTypedArray(),
                ends.map { it.toIndexedDbKey() }.toTypedArray())
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.oncomplete = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWith(runCatching {
                    val windows = result()
                    List(starts.size) { position ->
                        val window = windows[position]
                        when {
                            window == null -> null
                            window.length == 0 -> IndexedDbHistoryLogEvidence(emptyList(),emptyList())
                            else -> IndexedDbHistoryLogEvidence(
                                listOf(toByteArrayKey(window[0]) to toByteArrayValue(window[1])),
                                listOf(if (window[2] == null) null else toByteArrayValue(window[2])),
                            )
                        }
                    }
                })
            }
            transaction.onabort = { _: dynamic -> if (continuation.isActive) continuation.resume(null) }
        }
    }

    private fun scheduleShortLogWindows(
        log: dynamic, index: dynamic, keys: Array<Array<Int>>, starts: Array<Array<Int>>, ends: Array<Array<Int>>,
    ): () -> dynamic = js("""
    var bytes = 0;
    var oversized = false;
    var loads = [];
    starts.forEach((start, position) => {
        var scan = log.getAllRecords({query: IDBKeyRange.bound(start, ends[position]), count: 2});
        scan.onsuccess = () => {
            var rows = scan.result;
            if (oversized || rows.length === 2) return;
            if (rows.length === 0) { loads[position] = []; return; }
            var key = rows[0].key;
            var payload = rows[0].value;
            if (key.length !== start.length || payload == null) return;
            bytes += payload.length;
            if (bytes > 1024 * 1024) { oversized = true; loads = []; return; }
            var historyKey = key.slice(-8).map(byte => 255 - byte).concat(keys[position]);
            var copy = index.get(historyKey);
            copy.onsuccess = () => {
                if (oversized) return;
                if (copy.result != null) bytes += copy.result.length;
                if (bytes > 1024 * 1024) { oversized = true; loads = []; return; }
                loads[position] = [key,payload,copy.result == null ? null : copy.result];
            };
        };
    });
    return () => starts.map((_,position) => loads[position] == null ? null : loads[position]);
    """)

    override suspend fun readHistoryLogEvidence(
        modelId: UInt, recordKey: ByteArray, start: ByteArray, end: ByteArray, includeEnd: Boolean, limit: Int,
    ): IndexedDbHistoryLogEvidence? {
        if (!supportsReverseBulkRead()) return null
        val log = "c:$modelId"
        val index = "uh:$modelId"
        return suspendCancellableCoroutine { continuation ->
            val transaction = database.transaction(arrayOf(log, index), "readonly")
            val options = js("({})")
            options.query = createRange(start, true, end, includeEnd)
            options.direction = "prev"
            options.count = limit
            val request = transaction.objectStore(log).getAllRecords(options)
            val read = scheduleHistoryCopies(transaction, request, index, recordKey.toIndexedDbKey(), start.size)
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.oncomplete = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWith(runCatching {
                    IndexedDbHistoryLogEvidence(historyLogRows(request.result), historyLogCopies(read()))
                })
            }
            transaction.onabort = { _: dynamic -> if (continuation.isActive) continuation.resume(null) }
        }
    }

    private fun historyLogRows(rows: dynamic) =
        List(rows.length.unsafeCast<Int>()) { i -> toByteArrayKey(rows[i].key) to toByteArrayValue(rows[i].value) }

    private fun historyLogCopies(copies: dynamic): List<ByteArray?>? =
        if (copies == null) null else List(copies.length.unsafeCast<Int>()) { i ->
            if (copies[i] == null) null else toByteArrayValue(copies[i])
        }

    private fun scheduleHistoryCopies(transaction: dynamic, request: dynamic, indexStore: String,
        recordKey: Array<Int>, rowSize: Int): () -> dynamic = js("""
    var probes = null;
    request.onsuccess = () => {
        const rows = request.result;
        // The slow path can still use this range if scheduling a secondary
        // read would retain a large extra set of cloned values.
        if (rows.reduce((total,row) => total + (row.value == null ? 0 : row.value.length), 0) > 1024 * 1024) return;
        const index = transaction.objectStore(indexStore);
        probes = rows.map(row => {
            if (row.key.length !== rowSize) return null;
            const key = row.key.slice(-8).map(byte => 255 - byte).concat(recordKey);
            return index.get(key);
        });
    };
    return () => probes == null ? null : probes.map(probe => probe == null || probe.result == null ? null : probe.result);
    """)

    override suspend fun prepareHistoryPage(query: IndexedDbHistoryPageQuery): IndexedDbPreparedHistoryPage? {
        if (!supportsReverseBulkRead()) return null
        val snapshotStore = "ht:${query.modelId}"
        val changeStore = "c:${query.modelId}"
        return suspendCancellableCoroutine { continuation ->
            val historyStore = "uh:${query.modelId}"
            val stores = arrayOf("meta", snapshotStore, changeStore) + listOfNotNull(historyStore.takeIf { query.indexKey != null })
            val transaction = database.transaction(stores, "readonly")
            val meta = transaction.objectStore("meta")
            val schema = meta.get(SchemaRevisionMetadataKey.toIndexedDbKey())
            val revision = meta.get(TransactionRevisionKey.toIndexedDbKey())
            val snapshots = transaction.objectStore(snapshotStore)
            val anchorRange = createRange(query.snapshotStart, true, query.snapshotEnd, false)
            val anchor = snapshots.openCursor(anchorRange)
            val snapshotKeys = snapshots.getAllKeys(anchorRange, query.limit)
            val options = js("({})")
            options.query = createRange(query.changesStart, true, query.changesEnd, true)
            options.direction = "prev"
            options.count = query.limit
            val changes = transaction.objectStore(changeStore).getAllRecords(options)
            val read = query.indexKey?.let {
                scheduleHistoryCopies(transaction, changes, historyStore, it.toIndexedDbKey(), query.changesStart.size)
            }
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.oncomplete = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWith(runCatching {
                    val cursor = anchor.result
                    val rows = changes.result
                    val keys = snapshotKeys.result
                    val keyCount = keys.length.unsafeCast<Int>()
                    IndexedDbPreparedHistoryPage(
                        if (schema.result == null) null else toByteArrayValue(schema.result),
                        if (revision.result == null) null else toByteArrayValue(revision.result),
                        if (cursor == null) null else toByteArrayKey(cursor.key) to toByteArrayValue(cursor.value),
                        historyLogRows(rows),
                        if (keyCount < query.limit) List(keyCount) { i -> toByteArrayKey(keys[i]) } else null,
                        historyLogCopies(read?.invoke()),
                    )
                })
            }
            transaction.onabort = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB history page read aborted"))
            }
        }
    }

    override suspend fun readBackupSnapshotPair(modelId: UInt, creationKey: ByteArray, recordKey: ByteArray): List<ByteArray?> =
        suspendCancellableCoroutine { continuation ->
            val historic = "ht:$modelId"
            val current = "k:$modelId"
            val transaction = database.transaction(arrayOf("meta", historic, current), "readonly")
            val schema = transaction.objectStore("meta").get(SchemaRevisionMetadataKey.toIndexedDbKey())
            val creation = transaction.objectStore(historic).get(creationKey.toIndexedDbKey())
            val head = transaction.objectStore(current).get(recordKey.toIndexedDbKey())
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.oncomplete = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWith(runCatching {
                    listOf(schema.result, creation.result, head.result).map { if (it == null) null else toByteArrayValue(it) }
                })
            }
            transaction.onabort = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB backup snapshot read aborted"))
            }
        }

    override suspend fun getPair(firstStore: String, firstKey: ByteArray, secondStore: String, secondKey: ByteArray): Pair<ByteArray?, ByteArray?> {
        val (first, second) = readBatchValues(secondStore, listOf(firstKey, secondKey), leadingStore = firstStore)
        return first to second
    }

    override suspend fun readAddTarget(
        directory: String, tombstones: String, primary: List<String>, key: ByteArray, start: ByteArray, end: ByteArray?,
    ): IndexedDbAddTarget = suspendCancellableCoroutine { continuation ->
        val transaction = database.transaction(arrayOf(directory, tombstones) + primary, "readonly")
        val nativeKey = key.toIndexedDbKey()
        val record = transaction.objectStore(directory).get(nativeKey)
        val tombstone = transaction.objectStore(tombstones).get(nativeKey)
        var hasPrimaryRows = false
        continuation.invokeOnCancellation { abortTransaction(transaction) }
        transaction.onabort = { _: dynamic ->
            if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB add-target read aborted"))
        }
        transaction.oncomplete = { _: dynamic ->
            if (continuation.isActive) {
                continuation.resumeWith(runCatching {
                    IndexedDbAddTarget(
                        if (record.result == null) null else toByteArrayValue(record.result),
                        if (tombstone.result == null) null else toByteArrayValue(tombstone.result),
                        hasPrimaryRows,
                    )
                })
            }
        }
        record.onsuccess = { _: dynamic ->
            if (record.result == null && continuation.isActive) {
                val range = createRange(start, true, end, false)
                for (store in primary) {
                    val probe = transaction.objectStore(store).getKey(range)
                    probe.onsuccess = { _: dynamic -> if (probe.result != null) hasPrimaryRows = true }
                }
            }
        }
    }

    override suspend fun getBatchValues(storeName: String, keys: List<ByteArray>): List<ByteArray?> =
        readBatchValues(storeName, keys, leadingStore = null)

    override suspend fun <T> mapBatchValues(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        readBatchValues(storeName, keys, null, transform)

    override suspend fun <T> mapRecordsWithSchemaRevision(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        readBatchValues(storeName, listOf(SchemaRevisionMetadataKey) + keys, "meta", transform)

    // Keep ordinary full reads on the direct path, without per-result mapper dispatch.
    private suspend fun readBatchValues(
        storeName: String, keys: List<ByteArray>, leadingStore: String?,
    ): List<ByteArray?> {
        if (keys.isEmpty()) return emptyList()
        return suspendCancellableCoroutine { continuation ->
            val stores = if (leadingStore != null) arrayOf(leadingStore, storeName) else arrayOf(storeName)
            val transaction = database.transaction(stores, "readonly")
            val results = MutableList<ByteArray?>(keys.size) { null }
            var completed = false
            fun fail(message: String) {
                if (!completed) {
                    completed = true
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException(message))
                }
            }
            continuation.invokeOnCancellation {
                completed = true
                abortTransaction(transaction)
            }
            transaction.oncomplete = { _: dynamic ->
                if (!completed && continuation.isActive) {
                    completed = true
                    continuation.resume(results)
                }
            }
            transaction.onerror = { _: dynamic -> fail("IndexedDB batch read failed") }
            transaction.onabort = { _: dynamic -> fail("IndexedDB batch read aborted") }
            val store = transaction.objectStore(storeName)
            keys.forEachIndexed { index, key ->
                val source = if (leadingStore != null && index == 0) transaction.objectStore(leadingStore) else store
                val request = source.get(key.toIndexedDbKey())
                request.onsuccess = { _: dynamic ->
                    val value = request.result
                    if (!completed && value != null && value != undefined) results[index] = toByteArrayValue(value)
                }
                request.onerror = { _: dynamic -> fail("IndexedDB batch get failed") }
            }
        }
    }

    private suspend fun <T> readBatchValues(
        storeName: String, keys: List<ByteArray>, leadingStore: String?, transform: (Int, ByteArray?) -> T,
    ): List<T> {
        if (keys.isEmpty()) return emptyList()
        return suspendCancellableCoroutine { continuation ->
            val stores = if (leadingStore != null) arrayOf(leadingStore, storeName) else arrayOf(storeName)
            val transaction = database.transaction(stores, "readonly")
            val results = MutableList<T?>(keys.size) { null }
            var completed = false
            fun fail(error: Throwable) {
                if (!completed) {
                    completed = true
                    abortTransaction(transaction)
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
            continuation.invokeOnCancellation {
                completed = true
                abortTransaction(transaction)
            }
            transaction.oncomplete = { _: dynamic ->
                if (!completed && continuation.isActive) {
                    completed = true
                    @Suppress("UNCHECKED_CAST")
                    continuation.resume(results as List<T>)
                }
            }
            transaction.onerror = { _: dynamic -> fail(IllegalStateException("IndexedDB batch read failed")) }
            transaction.onabort = { _: dynamic -> fail(IllegalStateException("IndexedDB batch read aborted")) }
            val store = transaction.objectStore(storeName)
            keys.forEachIndexed { index, key ->
                val source = if (leadingStore != null && index == 0) transaction.objectStore(leadingStore) else store
                val request = source.get(key.toIndexedDbKey())
                request.onsuccess = { _: dynamic ->
                    try {
                        if (!completed) {
                            val value = request.result
                            results[index] = transform(index, if (value == null || value == undefined) null else toByteArrayValue(value))
                        }
                    } catch (error: Throwable) {
                        fail(error)
                    }
                }
                request.onerror = { _: dynamic -> fail(IllegalStateException("IndexedDB batch get failed")) }
            }
        }
    }

    override suspend fun hasAnyKeyInRange(stores: List<String>, start: ByteArray?, endExclusive: ByteArray?): Boolean =
        suspendCancellableCoroutine { continuation ->
            val transaction = database.transaction(stores.toTypedArray(), "readonly")
            val range = createRange(start, true, endExclusive, false)
            var found = false
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.oncomplete = { _: dynamic -> if (continuation.isActive) continuation.resume(found) }
            transaction.onabort = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB presence check aborted"))
            }
            for (store in stores) {
                val objectStore = transaction.objectStore(store)
                val request = if (range == null) objectStore.getAllKeys(null, 1) else objectStore.getKey(range)
                request.onsuccess = { _: dynamic ->
                    if (range == null) {
                        if (request.result.length.unsafeCast<Int>() != 0) found = true
                    } else if (request.result != null) found = true
                }
            }
        }

    override suspend fun probeKeys(stores: List<String>, probes: List<IndexedDbKeyProbe>): BooleanArray =
        suspendCancellableCoroutine { continuation ->
            val transaction = database.transaction(stores.toTypedArray(), "readonly")
            val results = BooleanArray(probes.size)
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.oncomplete = { _: dynamic -> if (continuation.isActive) continuation.resume(results) }
            transaction.onabort = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB batch presence check aborted"))
            }
            val sources = stores.map { transaction.objectStore(it) }
            probes.forEachIndexed { index, probe ->
                val query = if (probe.exact) probe.start.toIndexedDbKey() else createRange(probe.start, true, probe.endExclusive, false)
                for (source in sources) {
                    val request = source.getKey(query)
                    request.onsuccess = { _: dynamic -> if (request.result != null) results[index] = true }
                }
            }
        }

    override suspend fun readJournalPrunePrefix(
        acknowledgedThrough: ByteArray?, retentionLimit: Int,
    ): JournalPrunePrefix {
        require(retentionLimit >= 0) { "Journal retention limit must be nonnegative" }
        val (keys, remaining) = suspendCancellableCoroutine<Pair<dynamic, Int>> { continuation ->
            val transaction = database.transaction(arrayOf(CommitJournalStoreName), "readonly")
            val store = transaction.objectStore(CommitJournalStoreName)
            var keys: dynamic = null
            var remaining = 0
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.onabort = { _: dynamic ->
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException("IndexedDB journal prefix read aborted"))
                }
            }
            transaction.oncomplete = { _: dynamic ->
                if (continuation.isActive) continuation.resume(Pair(keys, remaining))
            }
            val total = store.count()
            val acknowledged = if (acknowledgedThrough == null) null else
                store.count(createRange(null, true, acknowledgedThrough, true))
            val lastCount = acknowledged ?: total
            lastCount.onsuccess = { _: dynamic ->
                val size = total.result.unsafeCast<Int>()
                val acknowledgedCount = if (acknowledged == null) 0 else acknowledged.result.unsafeCast<Int>()
                val limit = maxOf(acknowledgedCount, size - retentionLimit)
                remaining = size - limit
                if (limit > 0) {
                    val request = store.getAllKeys(undefined, limit)
                    request.onsuccess = { _: dynamic -> keys = request.result }
                }
            }
        }
        val prefix = if (keys == null) emptyList() else List(keys.length.unsafeCast<Int>()) { toByteArrayKey(keys[it]) }
        return JournalPrunePrefix(prefix, remaining)
    }

    override suspend fun getAllKeys(
        storeName: String, startKey: ByteArray?, endKey: ByteArray?, includeStart: Boolean, limit: Int?,
    ): List<ByteArray> {
        if (startKey != null && endKey != null) {
            val order = startKey.compareIndexedDbKey(endKey)
            if (order > 0 || (order == 0 && !includeStart)) return emptyList()
        }
        val transaction = database.transaction(arrayOf(storeName), "readonly")
        val keys = suspendCancellableCoroutine<dynamic> { continuation ->
            val range = createRange(startKey, includeStart, endKey, true)
            val store = transaction.objectStore(storeName)
            val request = if (limit == null) store.getAllKeys(range ?: undefined) else store.getAllKeys(range ?: undefined, limit)
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            request.onsuccess = { _: dynamic -> if (continuation.isActive) continuation.resume(request.result) }
            request.onerror = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB key read failed"))
            }
            transaction.onabort = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB key read aborted"))
            }
        }
        return List(keys.length.unsafeCast<Int>()) { toByteArrayKey(keys[it]) }
    }

    override suspend fun get(storeName: String, key: ByteArray): ByteArray? {
        val transaction = database.transaction(arrayOf(storeName), "readonly")
        val request = transaction.objectStore(storeName).get(key.toIndexedDbKey())
        val result = awaitNullableResult(request) ?: return null
        return toByteArrayValue(result)
    }

    override suspend fun put(storeName: String, key: ByteArray, value: ByteArray) =
        writeBatch(listOf(IndexedDbWriteOperation.Put(storeName, key, value)))

    override suspend fun delete(storeName: String, key: ByteArray) =
        writeBatch(listOf(IndexedDbWriteOperation.Delete(storeName, key)))

    override suspend fun writeBatch(operations: List<IndexedDbWriteOperation>) {
        if (operations.isEmpty()) return
        val changesSchema = operations.any { it.changesSchemaMetadata() }
        if (changesSchema && activeLeaseOwnerId() == null) {
            transaction(setOf("meta"), IndexedDbTransactionMode.READWRITE) { writeBatch(operations) }
            return
        }
        val writes = if (changesSchema) withSchemaRevision(operations) else operations

        activeLeaseOwnerId()?.let { ownerId ->
            writeBatchWithLease(writes, ownerId)
            return
        }

        val transaction = database.transaction(writes.map { it.storeName }.distinct().sorted().toTypedArray(), "readwrite")
        val completion = observeCompletion(transaction)
        try {
            for (operation in writes) {
                val store = transaction.objectStore(operation.storeName)
                when (operation) {
                    is IndexedDbWriteOperation.Delete ->
                        store.delete(operation.key.toIndexedDbKey())
                    is IndexedDbWriteOperation.Put ->
                        store.put(operation.value.toIndexedDbValue(), operation.key.toIndexedDbKey())
                }
            }
        } catch (cause: Throwable) {
            abortTransaction(transaction)
            throw cause
        }
        awaitWriteCompletion(transaction) { completion.await() }
    }

    private suspend fun writeBatchWithLease(
        operations: List<IndexedDbWriteOperation>,
        ownerId: String,
    ) {
        val storeNames = (operations.map { it.storeName } + writeLeaseStoreName)
            .distinct()
            .sorted()
            .toTypedArray()
        val transaction = database.transaction(storeNames, "readwrite")
        val completion = observeCompletion(transaction)
        val request = transaction.objectStore(writeLeaseStoreName).get(lockName)

        request.onsuccess = { _: dynamic ->
            val lease = request.result
            if (
                lease == null ||
                lease.ownerId?.unsafeCast<String>() != ownerId ||
                lease.expiresAt.unsafeCast<Double>() <= currentTimeMillis()
            ) {
                completion.completeExceptionally(
                    IndexedDbWriteLeaseLostException(databaseName)
                )
                abortTransaction(transaction)
            } else {
                try {
                    queueWriteOperations(transaction, operations)
                } catch (cause: Throwable) {
                    completion.completeExceptionally(cause)
                    abortTransaction(transaction)
                }
            }
        }
        request.onerror = { _: dynamic ->
            completion.completeExceptionally(
                IllegalStateException(request.error?.message?.unsafeCast<String>() ?: "IndexedDB write lease check failed")
            )
            abortTransaction(transaction)
        }

        awaitWriteCompletion(transaction) { completion.await() }
    }

    private fun queueWriteOperations(
        transaction: dynamic,
        operations: List<IndexedDbWriteOperation>,
    ) {
        for (operation in operations) {
            val store = transaction.objectStore(operation.storeName)
            when (operation) {
                is IndexedDbWriteOperation.Delete ->
                    store.delete(operation.key.toIndexedDbKey())
                is IndexedDbWriteOperation.Put ->
                    store.put(operation.value.toIndexedDbValue(), operation.key.toIndexedDbKey())
            }
        }
    }

    override suspend fun scan(
        storeName: String,
        startKey: ByteArray?,
        includeStart: Boolean,
        endKey: ByteArray?,
        includeEnd: Boolean,
        reverse: Boolean,
        limit: UInt,
    ): List<Pair<ByteArray, ByteArray>> {
        if (limit == 0u) return emptyList()

        if (startKey != null && endKey != null) {
            val comparison = startKey.compareIndexedDbKey(endKey)
            if (comparison > 0 || (comparison == 0 && (!includeStart || !includeEnd))) {
                return emptyList()
            }
        }

        val direction = if (reverse) "prev" else "next"
        val transaction = database.transaction(arrayOf(storeName), "readonly")
        val store = transaction.objectStore(storeName)
        val range = createRange(startKey, includeStart, endKey, includeEnd)
        if (reverse && limit in 2u..256u && jsTypeOf(store.getAllRecords) == "function") {
            val options = js("({})")
            options.query = range ?: undefined
            options.count = limit.toInt()
            options.direction = direction
            return awaitBulkRecordScan(store.getAllRecords(options), transaction)
        }
        // Pair both requests in one readonly transaction so keys and values share a view.
        if (!reverse && limit in 2u..256u) return awaitBulkScan(store, transaction, range, limit.toInt())
        val request = if (range == null) {
            store.openCursor(undefined, direction)
        } else {
            store.openCursor(range, direction)
        }

        return awaitCursorScan(request, transaction, limit)
    }

    private suspend fun awaitBulkRecordScan(request: dynamic, transaction: dynamic): List<Pair<ByteArray, ByteArray>> =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { abortTransaction(transaction) }
            transaction.oncomplete = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWith(runCatching {
                    val records = request.result
                    List(records.length.unsafeCast<Int>()) { index ->
                        toByteArrayKey(records[index].key) to toByteArrayValue(records[index].value)
                    }
                })
            }
            transaction.onabort = { _: dynamic ->
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("IndexedDB bulk record scan aborted"))
            }
        }

    private suspend fun awaitBulkScan(
        store: dynamic,
        transaction: dynamic,
        range: dynamic,
        limit: Int,
    ): List<Pair<ByteArray, ByteArray>> = suspendCancellableCoroutine { continuation ->
        var completed = false
        var keys: dynamic = null
        var values: dynamic = null
        fun fail(message: String) {
            if (!completed) {
                completed = true
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException(message))
            }
        }
        continuation.invokeOnCancellation {
            completed = true
            abortTransaction(transaction)
        }
        transaction.oncomplete = { _: dynamic ->
            if (!completed && continuation.isActive) {
                completed = true
                continuation.resume(List(keys.length.unsafeCast<Int>()) { index ->
                    toByteArrayKey(keys[index]) to toByteArrayValue(values[index])
                })
            }
        }
        transaction.onerror = { _: dynamic -> fail("IndexedDB bulk scan failed") }
        transaction.onabort = { _: dynamic -> fail("IndexedDB bulk scan aborted") }
        val keyRequest = store.getAllKeys(range ?: undefined, limit)
        val valueRequest = store.getAll(range ?: undefined, limit)
        keyRequest.onsuccess = { _: dynamic -> if (!completed) keys = keyRequest.result }
        valueRequest.onsuccess = { _: dynamic -> if (!completed) values = valueRequest.result }
        keyRequest.onerror = { _: dynamic -> fail("IndexedDB bulk key scan failed") }
        valueRequest.onerror = { _: dynamic -> fail("IndexedDB bulk value scan failed") }
    }

    private suspend fun awaitCursorScan(
        request: dynamic,
        transaction: dynamic,
        limit: UInt,
    ): List<Pair<ByteArray, ByteArray>> = suspendCancellableCoroutine { continuation ->
        val values = mutableListOf<Pair<ByteArray, ByteArray>>()
        var completed = false

        continuation.invokeOnCancellation {
            completed = true
            abortTransaction(transaction)
        }

        request.onsuccess = { _: dynamic ->
            if (!completed && continuation.isActive) {
                val cursor = request.result
                if (cursor == null) {
                    completed = true
                    continuation.resume(values)
                } else {
                    values.add(toByteArrayKey(cursor.key) to toByteArrayValue(cursor.value))
                    if (values.size.toUInt() >= limit) {
                        completed = true
                        continuation.resume(values)
                    } else {
                        cursor.unsafeCast<IndexedDbCursor>().continueCursor()
                    }
                }
            } else if (!completed) {
                completed = true
                abortTransaction(transaction)
            }
        }
        request.onerror = { _: dynamic ->
            if (!completed) {
                completed = true
                continuation.resumeWithException(
                    IllegalStateException(request.error?.message?.unsafeCast<String>() ?: "IndexedDB cursor request failed")
                )
            }
        }
    }

    override suspend fun close() {
        closeCommittedUpdateChannel(committedUpdateChannel)
        committedUpdateChannel = null
        database.close()
    }

    override fun setExternalCommitListener(listener: (() -> Unit)?) {
        closeCommittedUpdateChannel(committedUpdateChannel)
        committedUpdateChannel = listener?.let {
            openCommittedUpdateChannel(committedUpdateChannelName(databaseName), committedUpdateSenderId, it)
        }
    }

    override fun signalCommittedUpdate() {
        postBroadcastHint(committedUpdateChannelName(databaseName), committedUpdateSenderId)
    }

    override fun contextId() = committedUpdateSenderId

    override fun currentEpochMillis() = currentTimeMillis().toULong()
}

private fun supportsReverseBulkRead(): Boolean =
    js("typeof globalThis.IDBObjectStore === 'function' && typeof globalThis.IDBObjectStore.prototype.getAllRecords === 'function'")

private fun createRange(
    startKey: ByteArray?,
    includeStart: Boolean,
    endKey: ByteArray?,
    includeEnd: Boolean,
): dynamic = when {
    startKey != null && endKey != null ->
        idbKeyRange.bound(startKey.toIndexedDbKey(), endKey.toIndexedDbKey(), !includeStart, !includeEnd)
    startKey != null ->
        idbKeyRange.lowerBound(startKey.toIndexedDbKey(), !includeStart)
    endKey != null ->
        idbKeyRange.upperBound(endKey.toIndexedDbKey(), !includeEnd)
    else -> null
}

private fun ByteArray.toIndexedDbKey(): Array<Int> = Array(size) { index ->
    this[index].toInt() and 0xFF
}

private fun ByteArray.compareIndexedDbKey(other: ByteArray): Int {
    val sizeToCompare = minOf(size, other.size)
    for (index in 0 until sizeToCompare) {
        val left = this[index].toInt() and 0xFF
        val right = other[index].toInt() and 0xFF
        if (left != right) return left - right
    }
    return size - other.size
}

// IndexedDB clones values synchronously when put is queued. A second JavaScript
// buffer would only be copied again by the browser before returning from put.
private fun ByteArray.toIndexedDbValue(): dynamic = asDynamic()

private fun toByteArrayKey(value: dynamic): ByteArray =
    js("new Int8Array(value)").unsafeCast<ByteArray>()

// Each successful IndexedDB read owns its structured clone. Adopt that buffer;
// legacy numeric-array values still need conversion to Kotlin's signed bytes.
private fun toByteArrayValue(value: dynamic): ByteArray =
    if (js("value instanceof Int8Array").unsafeCast<Boolean>()) value.unsafeCast<ByteArray>()
    else js("new Int8Array(value)").unsafeCast<ByteArray>()

private suspend fun awaitResult(request: dynamic): dynamic = suspendCancellableCoroutine { continuation ->
    request.onsuccess = { _: dynamic -> continuation.resume(request.result) }
    request.onerror = { _: dynamic ->
        continuation.resumeWithException(IllegalStateException(request.error?.message?.unsafeCast<String>() ?: "IndexedDB request failed"))
    }
}

private class IndexedDbVersionChanged(message: String) : IllegalStateException(message)

private suspend fun awaitOpenResult(request: dynamic): dynamic = suspendCancellableCoroutine { continuation ->
    var completed = false
    var deliveredDatabase: dynamic = null
    fun closeDeliveredDatabase() {
        if (deliveredDatabase != null) {
            deliveredDatabase.close()
            deliveredDatabase = null
        }
    }
    continuation.invokeOnCancellation { closeDeliveredDatabase() }
    request.onsuccess = { _: dynamic ->
        if (!completed && continuation.isActive) {
            completed = true
            deliveredDatabase = request.result
            continuation.resume(deliveredDatabase)
            indexedDbOpenResumeHook?.invoke()
        } else {
            request.result.close()
        }
    }
    request.onerror = { _: dynamic ->
        if (!completed) {
            completed = true
            val error = request.error
            val message = error?.message?.unsafeCast<String>() ?: "IndexedDB open failed"
            val failure = if (error?.name == "VersionError") IndexedDbVersionChanged(message) else IllegalStateException(message)
            continuation.resumeWithException(failure)
        }
    }
    request.onblocked = { _: dynamic ->
        if (!completed) {
            completed = true
            continuation.resumeWithException(IllegalStateException("IndexedDB open blocked by another connection"))
        }
    }
}

private suspend fun awaitNullableResult(request: dynamic): dynamic = suspendCancellableCoroutine { continuation ->
    request.onsuccess = { _: dynamic -> continuation.resume(request.result) }
    request.onerror = { _: dynamic ->
        continuation.resumeWithException(IllegalStateException(request.error?.message?.unsafeCast<String>() ?: "IndexedDB request failed"))
    }
}

private fun observeCompletion(transaction: dynamic): CompletableDeferred<Unit> {
    val completion = CompletableDeferred<Unit>()
    transaction.oncomplete = { _: dynamic -> completion.complete(Unit) }
    transaction.onerror = { _: dynamic ->
        completion.completeExceptionally(
            IllegalStateException(transaction.error?.message?.unsafeCast<String>() ?: "IndexedDB transaction failed")
        )
    }
    transaction.onabort = { _: dynamic ->
        completion.completeExceptionally(
            IllegalStateException(transaction.error?.message?.unsafeCast<String>() ?: "IndexedDB transaction aborted")
        )
    }
    return completion
}

private suspend fun <T> awaitWriteCompletion(transaction: dynamic, block: suspend () -> T): T =
    try {
        block()
    } catch (exception: CancellationException) {
        abortTransaction(transaction)
        throw exception
    }

private fun abortTransaction(transaction: dynamic) {
    try {
        transaction.abort()
    } catch (_: Throwable) {
        // Transaction may already be inactive after a synchronous IndexedDB failure.
    }
}

private suspend fun <T> withBrowserWriteLock(
    database: dynamic,
    databaseName: String,
    lockName: String,
    block: suspend (leaseOwnerId: String) -> T,
): T = withIndexedDbWebLock(
    webLocksAvailable = hasWebLocks(),
    requestLock = { onAcquired, onError ->
        requestWebLock(lockName, { release -> onAcquired { releaseWebLock(release) } }, onError)
    },
    withLease = {
        val ownerId = createLeaseOwnerId()
        withIndexedDbLease(
            databaseName = databaseName,
            ownerId = ownerId,
            tryAcquire = { tryAcquireWriteLease(database, lockName, ownerId) },
            awaitSignal = { awaitWriteLeaseSignal(databaseName) },
            renew = { renewWriteLease(database, lockName, ownerId) },
            release = { releaseWriteLease(database, lockName, ownerId) },
            signalRelease = { signalWriteLeaseRelease(databaseName) },
            block = block,
        )
    },
)

private suspend fun tryAcquireWriteLease(
    database: dynamic,
    lockName: String,
    ownerId: String,
): Boolean = awaitLeaseTransaction(
    start = { onComplete, onError, onCancel ->
        acquireOrRenewWriteLease(database, lockName, ownerId, true, onComplete, onError, onCancel)
    },
    onLateAcquire = {
        try {
            releaseIndexedDbWriteLease(database, lockName, ownerId, {}, {})
        } catch (_: Throwable) {
            // Best effort: cancellation may close the database concurrently.
        }
    },
)

private suspend fun renewWriteLease(
    database: dynamic,
    lockName: String,
    ownerId: String,
): Boolean = awaitLeaseTransaction(
    start = { onComplete, onError, onCancel ->
        acquireOrRenewWriteLease(database, lockName, ownerId, false, onComplete, onError, onCancel)
    },
)

private fun acquireOrRenewWriteLease(
    database: dynamic,
    lockName: String,
    ownerId: String,
    allowExpiredOwner: Boolean,
    onComplete: (Boolean) -> Unit,
    onError: (String) -> Unit,
    onCancel: (() -> Unit) -> Unit,
) {
    // Raw JS blocks can capture function locals, but not top-level Kotlin constants.
    // Keep the store name in a local so generated JS does not resolve an undefined
    // `writeLeaseStoreName` global when the Web Locks fallback is used.
    val leaseStoreName = writeLeaseStoreName
    val leaseDurationMillis = writeLeaseDurationMillis
    val handoffHook = indexedDbLeaseAcquisitionHandoffHook
    js(
        """
        let completed = false;
        let cancelled = false;
        let acquired = false;
        const transaction = database.transaction([leaseStoreName], "readwrite");
        const store = transaction.objectStore(leaseStoreName);
        const request = store.get(lockName);
        const fail = (message) => {
            if (!completed) {
                completed = true;
                onError(message);
            }
        };
        const abort = () => {
            try {
                transaction.abort();
            } catch (_) {
            }
        };
        request.onsuccess = () => {
            if (cancelled || completed) return;
            const now = Date.now();
            const current = request.result;
            if (
                current === undefined ||
                current.ownerId === ownerId ||
                (allowExpiredOwner && current.expiresAt <= now)
            ) {
                try {
                    store.put({ ownerId, expiresAt: now + leaseDurationMillis }, lockName);
                    acquired = true;
                } catch (error) {
                    abort();
                    fail(error && error.message ? error.message : "IndexedDB write lease update failed");
                }
            }
        };
        transaction.oncomplete = () => {
            if (!completed) {
                completed = true;
                if (acquired && !cancelled && handoffHook) handoffHook();
                onComplete(acquired);
            }
        };
        transaction.onerror = () => fail(
            transaction.error && transaction.error.message
                ? transaction.error.message
                : "IndexedDB write lease transaction failed"
        );
        transaction.onabort = () => fail(
            transaction.error && transaction.error.message
                ? transaction.error.message
                : "IndexedDB write lease transaction aborted"
        );
        onCancel(() => {
            // An aborted request may still deliver success. A committed lease must
            // report completion so the cancelled waiter can release its ownership.
            cancelled = true;
            if (!completed) abort();
        });
        """
    )
}

private suspend fun releaseWriteLease(
    database: dynamic,
    lockName: String,
    ownerId: String,
): Unit = suspendCancellableCoroutine { continuation ->
    releaseIndexedDbWriteLease(
        database,
        lockName,
        ownerId,
        { if (continuation.isActive) continuation.resume(Unit) },
        { message ->
            if (continuation.isActive) {
                continuation.resumeWithException(IllegalStateException(message))
            }
        },
    )
}

private fun releaseIndexedDbWriteLease(
    database: dynamic,
    lockName: String,
    ownerId: String,
    onComplete: () -> Unit,
    onError: (String) -> Unit,
) {
    // See acquireOrRenewWriteLease: raw JS may only reference function locals.
    val leaseStoreName = writeLeaseStoreName
    js(
        """
        let completed = false;
        const transaction = database.transaction([leaseStoreName], "readwrite");
        const store = transaction.objectStore(leaseStoreName);
        const request = store.get(lockName);
        const fail = (message) => {
            if (!completed) {
                completed = true;
                onError(message);
            }
        };
        request.onsuccess = () => {
            if (request.result && request.result.ownerId === ownerId) {
                try {
                    store.delete(lockName);
                } catch (error) {
                    try { transaction.abort(); } catch (_) {}
                    fail(error && error.message ? error.message : "IndexedDB write lease release failed");
                }
            }
        };
        transaction.oncomplete = () => {
            if (!completed) {
                completed = true;
                onComplete();
            }
        };
        transaction.onerror = () => fail(
            transaction.error && transaction.error.message
                ? transaction.error.message
                : "IndexedDB write lease release failed"
        );
        transaction.onabort = () => fail(
            transaction.error && transaction.error.message
                ? transaction.error.message
                : "IndexedDB write lease release aborted"
        );
        """
    )
}

private suspend fun awaitWriteLeaseSignal(databaseName: String): Unit =
    suspendCancellableCoroutine { continuation ->
        waitForWriteLeaseSignal(
            writeLeaseChannelName(databaseName),
            writeLeaseRetryMillis,
        ) {
            if (continuation.isActive) continuation.resume(Unit)
        }
    }

private fun waitForWriteLeaseSignal(
    channelName: String,
    timeoutMillis: Int,
    onComplete: () -> Unit,
) {
    js(
        """
        let completed = false;
        const channel = typeof BroadcastChannel === "function"
            ? new BroadcastChannel(channelName)
            : null;
        const finish = () => {
            if (!completed) {
                completed = true;
                if (channel) channel.close();
                onComplete();
            }
        };
        if (channel) channel.onmessage = finish;
        setTimeout(finish, timeoutMillis);
        """
    )
}

private fun signalWriteLeaseRelease(databaseName: String): Unit =
    postBroadcastHint(writeLeaseChannelName(databaseName), "released")

private fun createLeaseOwnerId(): String =
    js("Date.now().toString(36) + '-' + Math.random().toString(36).slice(2)").unsafeCast<String>()

private fun currentTimeMillis(): Double =
    js("Date.now()").unsafeCast<Double>()

private fun writeLeaseChannelName(databaseName: String): String =
    "maryk-indexeddb-lease:$databaseName"

private fun committedUpdateChannelName(databaseName: String): String =
    "maryk-indexeddb-updates:$databaseName"

private fun openCommittedUpdateChannel(channelName: String, senderId: String, listener: () -> Unit): dynamic = js(
    """
    (function() {
        if (typeof BroadcastChannel !== "function") return null;
        const channel = new BroadcastChannel(channelName);
        channel.onmessage = event => { if (event.data !== senderId) listener(); };
        return channel;
    })()
    """
)

private fun closeCommittedUpdateChannel(channel: dynamic) {
    js("if (channel) channel.close()")
}

private fun postBroadcastHint(channelName: String, message: String) {
    js(
        """
        if (typeof BroadcastChannel === "function") {
            try {
                const channel = new BroadcastChannel(channelName);
                try {
                    channel.postMessage(message);
                } finally {
                    channel.close();
                }
            } catch (_) {
                // Journal polling and lease acquisition retries also work without a notification.
            }
        }
        """
    )
}

private const val writeLeaseStoreName = "__maryk_write_lease"
private const val writeLeaseDurationMillis = 30_000
private const val writeLeaseRetryMillis = 100

internal var indexedDbLeaseAcquisitionHandoffHook: (() -> Unit)? = null
internal var indexedDbOpenResumeHook: (() -> Unit)? = null

private fun hasWebLocks(): Boolean =
    js(
        """
        (function() {
            try {
                return typeof navigator !== "undefined" &&
                    !!navigator.locks &&
                    typeof navigator.locks.request === "function";
            } catch (_) {
                return false;
            }
        })()
        """
    ).unsafeCast<Boolean>()

private fun requestWebLock(
    lockName: String,
    onAcquired: (dynamic) -> Unit,
    onError: (String) -> Unit,
) {
    js(
        """
        try {
            const locks = navigator.locks;
            if (!locks || typeof locks.request !== "function") {
                throw new Error("Web Locks API is unavailable");
            }
            locks.request(lockName, { mode: "exclusive" }, () => new Promise((resolve) => {
                onAcquired(resolve);
            })).catch((error) => {
                onError(error && error.message ? error.message : "Could not acquire IndexedDB write lock");
            });
        } catch (error) {
            onError(error && error.message ? error.message : "Could not acquire IndexedDB write lock");
        }
        """
    )
}

private fun releaseWebLock(release: dynamic) {
    release()
}

private external val indexedDB: dynamic

private external val IDBKeyRange: dynamic

private val idbKeyRange get() = IDBKeyRange

private external interface IndexedDbCursor {
    @JsName("continue")
    fun continueCursor()
}
