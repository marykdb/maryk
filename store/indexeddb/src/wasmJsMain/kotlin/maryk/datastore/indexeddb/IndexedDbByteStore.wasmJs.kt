@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package maryk.datastore.indexeddb

import maryk.core.properties.types.Bytes
import maryk.datastore.shared.DEFAULT_READ_PAGE_BYTES
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsNumber
import kotlin.js.JsString
import kotlin.js.js
import kotlin.js.toInt
import kotlin.js.toJsNumber
import kotlin.js.toJsString
import kotlin.js.unsafeCast

internal actual suspend fun openPlatformIndexedDbByteStore(
    databaseName: String,
    objectStoreNames: Set<String>,
    version: Int,
): IndexedDbByteStore {
    val requiredObjectStoreNames = objectStoreNames + writeLeaseStoreName
    val storeNames = JsArray<JsString>().also { array ->
        requiredObjectStoreNames.sorted().forEachIndexed { index, storeName ->
            array[index] = storeName.toJsString()
        }
    }

    val database = suspendCancellableCoroutine { continuation ->
        var deliveredDatabase: JsAny? = null
        fun closeDeliveredDatabase() {
            deliveredDatabase?.let {
                closeIndexedDb(it)
                deliveredDatabase = null
            }
        }
        val cancelOpen = openIndexedDb(
            databaseName = databaseName,
            storeNames = storeNames,
            version = version,
            onSuccess = {
                if (continuation.isActive) {
                    deliveredDatabase = it
                    continuation.resume(it)
                    indexedDbOpenResumeHook?.invoke()
                } else {
                    closeIndexedDb(it)
                }
            },
            onError = {
                if (continuation.isActive) {
                    continuation.resumeWithException(IllegalStateException(it))
                }
            },
        )
        continuation.invokeOnCancellation {
            cancelOpen()
            closeDeliveredDatabase()
        }
    }

    return WasmIndexedDbByteStore(database, databaseName, "maryk-indexeddb:$databaseName")
}

internal actual suspend fun <T> IndexedDbByteStore.withStartupWriteLock(
    block: suspend (IndexedDbByteStore) -> T,
): T = coroutineScope {
    (this@withStartupWriteLock as WasmIndexedDbByteStore).withStartupWriteLock(block)
}

private fun setIndexedDbVersionChangeListener(database: JsAny, listener: () -> Unit) {
    js(
        """
        database.onversionchange = () => {
            database.close();
            listener();
        };
        """
    )
}

internal actual fun IndexedDbByteStore.dataObjectStoreNames(): List<String> =
    (this as WasmIndexedDbByteStore).dataStoreNames

private fun indexedDbObjectStoreNames(database: JsAny): JsArray<JsString> =
    js("Array.from(database.objectStoreNames)")

private class WasmIndexedDbByteStore(
    private val database: JsAny,
    private val databaseName: String,
    private val lockName: String,
) : AtomicIndexedDbByteStore, IndexedDbPageReader, IndexedDbLifecycleAware, IndexedDbBatchReadStore, IndexedDbKeyReadStore, IndexedDbSchemaReadStore,
    IndexedDbKeyRangeProbe, IndexedDbPairReadStore, IndexedDbJournalPruneReadStore, IndexedDbAddTargetReadStore,
    IndexedDbBatchKeyProbe, IndexedDbSchemaRangeReadStore, IndexedDbHistoryPageReadStore, IndexedDbBackupSnapshotReadStore, IndexedDbHistoryLogEvidenceStore {
    // Startup handlers can call the datastore actor, which runs in a separate coroutine.
    // The store is not exposed to general callers until this startup-only owner is cleared.
    private val pageSizes = IndexedDbPageSizes(databaseName)
    private var startupLeaseOwnerId: String? = null
    private var committedUpdateChannel: JsAny? = null
    private val committedUpdateSenderId = createLeaseOwnerId()
    private var closeListener: (() -> Unit)? = null

    init {
        setIndexedDbVersionChangeListener(database) {
            closeListener?.invoke()
        }
    }

    val dataStoreNames by lazy {
        val names = indexedDbObjectStoreNames(database)
        List(names.length) { names[it]!!.toString() }.filterNot { it == writeLeaseStoreName }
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
        readIndexedDbSchemaAndFirstRow(database, store, SchemaRevisionMetadataKey.toIndexedDbKey(),
            start.toIndexedDbKey(), endExclusive?.toIndexedDbKey(),
            onSuccess = { schema, key, value ->
                if (continuation.isActive) continuation.resumeWith(runCatching {
                    val row = key?.let { it.toByteArrayFromIndexed() to checkNotNull(value).toByteArrayFromIndexed() }
                    IndexedDbSchemaRangeRead(schema?.toByteArrayFromIndexed(), row)
                })
            },
            onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
            onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
        )
    }

    override suspend fun readShortHistoryLogWindows(
        modelId: UInt, keys: List<ByteArray>, starts: List<ByteArray>, ends: List<ByteArray>,
    ): List<IndexedDbHistoryLogEvidence?>? {
        if (!supportsReverseBulkRead()) return null
        fun List<ByteArray>.asNativeKeys() = JsArray<JsArray<JsNumber>>().also { output ->
            forEachIndexed { index, key -> output[index] = key.toIndexedDbKey() }
        }
        return suspendCancellableCoroutine { continuation ->
            readIndexedDbShortLogWindows(database, "c:$modelId", "uh:$modelId",
                keys.asNativeKeys(), starts.asNativeKeys(), ends.asNativeKeys(),
                onSuccess = { windows ->
                    if (continuation.isActive) continuation.resumeWith(runCatching {
                        List(starts.size) { index ->
                            val window = windows[index]?.unsafeCast<JsArray<JsAny?>>()
                            when {
                                window == null -> null
                                window.length == 0 -> IndexedDbHistoryLogEvidence(emptyList(),emptyList())
                                else -> IndexedDbHistoryLogEvidence(
                                    listOf(checkNotNull(window[0]).toByteArrayFromIndexed() to checkNotNull(window[1]).toByteArrayFromIndexed()),
                                    listOf(window[2]?.toByteArrayFromIndexed()),
                                )
                            }
                        }
                    })
                },
                onError = { if (continuation.isActive) continuation.resume(null) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
    }

    override suspend fun readHistoryLogEvidence(
        modelId: UInt, recordKey: ByteArray, start: ByteArray, end: ByteArray, includeEnd: Boolean, limit: Int,
    ): IndexedDbHistoryLogEvidence? {
        return suspendCancellableCoroutine { continuation ->
            readIndexedDbHistoryLog(historyCursor(), DEFAULT_READ_PAGE_BYTES, database, "c:$modelId", "uh:$modelId",
                start.toIndexedDbKey(), end.toIndexedDbKey(), includeEnd, limit, recordKey.toIndexedDbKey(), start.size,
                onSuccess = { rows, copies ->
                    if (continuation.isActive) continuation.resumeWith(runCatching {
                        IndexedDbHistoryLogEvidence(rows.toPairList(), copies?.toList()?.map { it?.toByteArrayFromIndexed() })
                    })
                },
                onError = { if (continuation.isActive) continuation.resume(null) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
    }

    override suspend fun prepareHistoryPage(query: IndexedDbHistoryPageQuery): IndexedDbPreparedHistoryPage? {
        if (!supportsReverseBulkRead()) return null
        return suspendCancellableCoroutine { continuation ->
            readIndexedDbHistoryPage(historyCursor(), DEFAULT_READ_PAGE_BYTES, database, "ht:${query.modelId}", "c:${query.modelId}",
                SchemaRevisionMetadataKey.toIndexedDbKey(), TransactionRevisionKey.toIndexedDbKey(),
                query.snapshotStart.toIndexedDbKey(), query.snapshotEnd?.toIndexedDbKey(),
                query.changesStart.toIndexedDbKey(), query.changesEnd.toIndexedDbKey(), query.limit,
                "uh:${query.modelId}", query.indexKey?.toIndexedDbKey(), query.changesStart.size,
                onSuccess = { schema, revision, owner, snapshot, changes, keys, copies ->
                    if (continuation.isActive) continuation.resumeWith(runCatching {
                        IndexedDbPreparedHistoryPage(
                            schema?.toByteArrayFromIndexed(), revision?.toByteArrayFromIndexed(),
                            owner?.let { it.toByteArrayFromIndexed() to checkNotNull(snapshot).toByteArrayFromIndexed() },
                            changes.toPairList(),
                            keys?.toList()?.map { it.toByteArrayFromIndexed() },
                            copies?.toList()?.map { it?.toByteArrayFromIndexed() },
                        )
                    })
                },
                onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
    }

    override suspend fun readBackupSnapshotPair(modelId: UInt, creationKey: ByteArray, recordKey: ByteArray): List<ByteArray?> =
        suspendCancellableCoroutine { continuation ->
            readIndexedDbBackupSnapshotPair(database, "ht:$modelId", "k:$modelId",
                SchemaRevisionMetadataKey.toIndexedDbKey(), creationKey.toIndexedDbKey(), recordKey.toIndexedDbKey(),
                onSuccess = { schema, creation, head ->
                    if (continuation.isActive) continuation.resumeWith(runCatching {
                        listOf(schema, creation, head).map { it?.toByteArrayFromIndexed() }
                    })
                },
                onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }

    override suspend fun getPair(firstStore: String, firstKey: ByteArray, secondStore: String, secondKey: ByteArray): Pair<ByteArray?, ByteArray?> {
        val (first, second) = readBatchValues(secondStore, listOf(firstKey, secondKey), leadingStore = firstStore)
        return first to second
    }

    override suspend fun readAddTarget(
        directory: String, tombstones: String, primary: List<String>, key: ByteArray, start: ByteArray, end: ByteArray?,
    ): IndexedDbAddTarget {
        val nativeStores = JsArray<JsString>().also { array ->
            primary.forEachIndexed { index, name -> array[index] = name.toJsString() }
        }
        return suspendCancellableCoroutine { continuation ->
            readIndexedDbAddTarget(database, directory, tombstones, nativeStores, key.toIndexedDbKey(),
                start.toIndexedDbKey(), end?.toIndexedDbKey(), onSuccess = { record, tombstone, hasPrimaryRows ->
                    if (continuation.isActive) continuation.resumeWith(runCatching {
                        IndexedDbAddTarget(record?.toByteArrayFromIndexed(), tombstone?.toByteArrayFromIndexed(), hasPrimaryRows)
                    })
                }, onError = {
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it))
                }, onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
    }

    override suspend fun getBatchValues(storeName: String, keys: List<ByteArray>): List<ByteArray?> =
        readBatchValues(storeName, keys, leadingStore = null)

    override suspend fun <T> mapBatchValues(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        readBatchValues(storeName, keys, null, transform)

    override suspend fun <T> mapSnapshotWindow(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        readBatchValues(storeName, keys, null, transform, bounded = true)

    override suspend fun <T> mapRecordsWithSchemaRevision(storeName: String, keys: List<ByteArray>, transform: (Int, ByteArray?) -> T): List<T> =
        readBatchValues(storeName, listOf(SchemaRevisionMetadataKey) + keys, "meta", transform)

    private suspend fun readBatchValues(storeName: String, keys: List<ByteArray>, leadingStore: String?): List<ByteArray?> =
        readBatchValues(storeName, keys, leadingStore, { _, value -> value })

    private suspend fun <T> readBatchValues(
        storeName: String, keys: List<ByteArray>, leadingStore: String?, transform: (Int, ByteArray?) -> T, bounded: Boolean = false,
    ): List<T> {
        if (keys.isEmpty()) return emptyList()
        val nativeKeys = JsArray<JsArray<JsNumber>>()
        keys.forEachIndexed { index, key -> nativeKeys[index] = key.toIndexedDbKey() }
        val results = MutableList<T?>(keys.size) { null }
        var remaining = DEFAULT_READ_PAGE_BYTES.toLong()
        var received = 0
        return suspendCancellableCoroutine { continuation ->
            var cancelRead: (() -> Unit)? = null
            getIndexedDbValues(database, storeName, nativeKeys, leadingStore?.toJsString(), bounded,
                onValue = { index, value ->
                    if (continuation.isActive) {
                        try {
                            val bytes = value?.toByteArrayFromIndexed()
                            results[index] = transform(index, bytes)
                            if (bounded) {
                                remaining -= keys[index].size.toLong() + (bytes?.size ?: 0)
                                received++
                            }
                        } catch (error: Throwable) {
                            cancelRead?.invoke()
                            continuation.resumeWithException(error)
                        }
                    }
                    continuation.isActive && remaining > 0
                },
                onSuccess = {
                    if (continuation.isActive) {
                        @Suppress("UNCHECKED_CAST")
                        continuation.resume((if (bounded) results.subList(0, received) else results) as List<T>)
                    }
                },
                onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
                onCancel = { cancel -> cancelRead = cancel; continuation.invokeOnCancellation { cancel() } },
            )
        }
    }

    override suspend fun hasAnyKeyInRange(stores: List<String>, start: ByteArray?, endExclusive: ByteArray?): Boolean {
        val nativeStores = JsArray<JsString>().also { array ->
            stores.forEachIndexed { index, name -> array[index] = name.toJsString() }
        }
        return suspendCancellableCoroutine { continuation ->
            probeIndexedDbKeys(database, nativeStores, start?.toIndexedDbKey(), endExclusive?.toIndexedDbKey(),
                onSuccess = { if (continuation.isActive) continuation.resume(it) },
                onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
    }

    override suspend fun probeKeys(stores: List<String>, probes: List<IndexedDbKeyProbe>): BooleanArray {
        val nativeStores = JsArray<JsString>()
        stores.forEachIndexed { index, store -> nativeStores[index] = store.toJsString() }
        val queries = JsArray<JsAny>()
        probes.forEachIndexed { index, probe ->
            val start = probe.start.toIndexedDbKey()
            queries[index] = if (probe.exact) start else indexedDbProbeRange(start, probe.endExclusive?.toIndexedDbKey())
        }
        return suspendCancellableCoroutine { continuation ->
            val results = BooleanArray(probes.size)
            probeIndexedDbKeyBatch(database, nativeStores, queries,
                onFound = { results[it] = true },
                onSuccess = { if (continuation.isActive) continuation.resume(results) },
                onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
    }

    override suspend fun readJournalPrunePrefix(
        acknowledgedThrough: ByteArray?, retentionLimit: Int,
    ): JournalPrunePrefix {
        require(retentionLimit >= 0) { "Journal retention limit must be nonnegative" }
        val (keys, remaining) = suspendCancellableCoroutine<Pair<JsArray<JsAny>, Int>> { continuation ->
            readIndexedDbJournalPrunePrefix(database, CommitJournalStoreName, acknowledgedThrough?.toIndexedDbKey(), retentionLimit,
                onSuccess = { keys, remaining ->
                    if (continuation.isActive) continuation.resume(keys to remaining)
                },
                onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
        return JournalPrunePrefix(keys.toList().map { it.toByteArrayFromIndexed() }, remaining)
    }

    override suspend fun getAllKeys(
        storeName: String, startKey: ByteArray?, endKey: ByteArray?, includeStart: Boolean, limit: Int?,
    ): List<ByteArray> {
        if (startKey != null && endKey != null) {
            val order = startKey.compareIndexedDbKey(endKey)
            if (order > 0 || (order == 0 && !includeStart)) return emptyList()
        }
        val keys = suspendCancellableCoroutine<JsArray<JsAny>> { continuation ->
            getIndexedDbKeys(database, storeName, startKey?.toIndexedDbKey(), endKey?.toIndexedDbKey(), includeStart, limit ?: 0,
                onSuccess = { if (continuation.isActive) continuation.resume(it) },
                onError = { if (continuation.isActive) continuation.resumeWithException(IllegalStateException(it)) },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
        }
        return keys.toList().map { it.toByteArrayFromIndexed() }
    }

    override suspend fun get(storeName: String, key: ByteArray): ByteArray? {
        val result = suspendCancellableCoroutine<JsAny?> { continuation ->
            getIndexedDbValue(
                database = database,
                storeName = storeName,
                key = key.toIndexedDbKey(),
                onSuccess = { continuation.resume(it) },
                onError = { continuation.resumeWithException(IllegalStateException(it)) },
            )
        } ?: return null

        return result.toByteArrayFromIndexed()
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

        val leaseOwnerId = activeLeaseOwnerId()?.toJsString()
        val indexedOperations = JsArray<JsAny>().also { array ->
            writes.forEachIndexed { index, operation ->
                array[index] = when (operation) {
                    is IndexedDbWriteOperation.Delete -> createDeleteOperation(
                        storeName = operation.storeName,
                        key = operation.key.toIndexedDbKey(),
                    )
                    is IndexedDbWriteOperation.Put -> createPutOperation(
                        storeName = operation.storeName,
                        key = operation.key.toIndexedDbKey(),
                        value = operation.value.toIndexedDbValue(),
                    )
                }
            }
        }

        val plan = if (supportsReverseBulkRead()) pageSizes.plan(writes) else null
        suspendCancellableCoroutine<Unit> { continuation ->
            writeIndexedDbBatch(
                database = database,
                operations = indexedOperations,
                directory = plan?.store?.toJsString(),
                revisionKey = plan?.previous?.let { TransactionRevisionKey.toIndexedDbKey() },
                leaseStoreName = writeLeaseStoreName,
                lockName = lockName,
                leaseOwnerId = leaseOwnerId,
                onSuccess = { empty, previous ->
                    if (plan != null) pageSizes.committed(plan, empty, previous?.toByteArrayFromIndexed()?.let(::Bytes))
                    continuation.resume(Unit)
                },
                onError = { message, leaseLost ->
                    continuation.resumeWithException(
                        if (leaseLost) IndexedDbWriteLeaseLostException(databaseName) else IllegalStateException(message)
                    )
                },
                onCancel = { cancel -> continuation.invokeOnCancellation { cancel() } },
            )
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
    ) = scanPage(storeName, startKey, includeStart, endKey, includeEnd, reverse, limit, 0)

    override suspend fun scanPage(
        storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?,
        includeEnd: Boolean, reverse: Boolean, limit: UInt, byteLimit: Int,
    ): List<Pair<ByteArray, ByteArray>> {
        if (limit == 0u) return emptyList()

        if (startKey != null && endKey != null) {
            val comparison = startKey.compareIndexedDbKey(endKey)
            if (comparison > 0 || (comparison == 0 && (!includeStart || !includeEnd))) {
                return emptyList()
            }
        }

        val window = if ("meta" in dataStoreNames) pageSizes.window(
            storeName, startKey, includeStart, endKey, includeEnd, reverse, limit, byteLimit,
        ) else null
        var revision: Bytes? = null
        val rows = suspendCancellableCoroutine<JsArray<JsAny>> { continuation ->
            val cancelScan = scanIndexedDbValues(
                database = database,
                storeName = storeName,
                startKey = startKey?.toIndexedDbKey(),
                includeStart = includeStart,
                endKey = endKey?.toIndexedDbKey(),
                includeEnd = includeEnd,
                reverse = reverse,
                limit = limit.toIndexedDbLimit(),
                byteLimit = byteLimit,
                revisionKey = window?.let { TransactionRevisionKey.toIndexedDbKey() },
                measuredCount = { observed ->
                    revision = observed?.toByteArrayFromIndexed()?.let(::Bytes)
                    pageSizes.count(checkNotNull(window), revision)
                },
                onSuccess = {
                    if (continuation.isActive) {
                        continuation.resume(it)
                    }
                },
                onError = {
                    if (continuation.isActive) {
                        continuation.resumeWithException(IllegalStateException(it))
                    }
                },
            )
            continuation.invokeOnCancellation { cancelScan() }
        }

        val pairs = rows.toPairList()
        if (window != null) pageSizes.remember(window, revision, pairs)
        return pairs
    }

    override suspend fun close() {
        committedUpdateChannel?.let(::closeCommittedUpdateChannel)
        committedUpdateChannel = null
        closeIndexedDb(database)
    }

    override fun setExternalCommitListener(listener: (() -> Unit)?) {
        committedUpdateChannel?.let(::closeCommittedUpdateChannel)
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

private fun ByteArray.toIndexedDbKey(): JsArray<JsNumber> =
    JsArray<JsNumber>().also { array ->
        forEachIndexed { index, byte ->
            array[index] = (byte.toInt() and 0xFF).toJsNumber()
        }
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

private fun ByteArray.toIndexedDbValue(): JsArray<JsNumber> =
    JsArray<JsNumber>().also { array ->
        forEachIndexed { index, byte ->
            array[index] = byte.toInt().toJsNumber()
        }
    }

private fun JsAny.toByteArrayFromIndexed(): ByteArray {
    val array = unsafeCast<JsArray<JsNumber>>()
    return ByteArray(array.length) { index -> array[index]!!.toInt().toByte() }
}

private fun UInt.toIndexedDbLimit(): Int =
    if (this > Int.MAX_VALUE.toUInt()) Int.MAX_VALUE else toInt()

private fun JsArray<JsAny>.toPairList(): List<Pair<ByteArray, ByteArray>> =
    toList().map { row ->
        val rowArray = row.unsafeCast<JsArray<JsAny>>()
        rowArray[0]!!.toByteArrayFromIndexed() to rowArray[1]!!.toByteArrayFromIndexed()
    }

private fun openIndexedDb(
    databaseName: String,
    storeNames: JsArray<JsString>,
    version: Int,
    onSuccess: (JsAny) -> Unit,
    onError: (String) -> Unit,
): () -> Unit {
    js(
        """
        const missingStores = (db) => {
            const existing = new Set(Array.from(db.objectStoreNames));
            return storeNames.filter((name) => !existing.has(name));
        };

        let finished = false;
        let cancelled = false;
        const finishSuccess = (db) => {
            if (!finished) {
                finished = true;
                if (cancelled) {
                    db.close();
                } else {
                    onSuccess(db);
                }
            }
        };
        const finishError = (message) => {
            if (!finished) {
                finished = true;
                // An IDB open blocked by another connection may still succeed after the
                // caller has received this error. Make that late success self-cleaning.
                cancelled = true;
                onError(message);
            }
        };

        const startOpen = (requestedVersion) => {
            const request = requestedVersion === 1
                ? globalThis.indexedDB.open(databaseName)
                : globalThis.indexedDB.open(databaseName, requestedVersion);
            request.onupgradeneeded = () => {
                const db = request.result;
                for (const name of missingStores(db)) db.createObjectStore(name);
            };
            request.onsuccess = () => {
                const db = request.result;
                if (cancelled) {
                    db.close();
                    return;
                }
                const missing = missingStores(db);
                if (missing.length > 0) {
                    if (version !== 1) {
                        db.close();
                        finishError("IndexedDB database " + databaseName + " at explicit version " + version + " is missing object stores: " + missing.join(", "));
                        return;
                    }
                    const nextVersion = db.version + 1;
                    db.close();
                    startOpen(nextVersion);
                    return;
                }
                db.onversionchange = () => db.close();
                finishSuccess(db);
            };
            request.onerror = () => {
                if (!cancelled && version === 1 && requestedVersion !== 1 && request.error?.name === "VersionError") {
                    startOpen(1);
                } else {
                    finishError(request.error?.message ?? "IndexedDB open failed");
                }
            };
            request.onblocked = () => finishError("IndexedDB open blocked by another connection");
        };

        startOpen(version);
        return () => { cancelled = true; };
        """
    )
}

private fun createPutOperation(
    storeName: String,
    key: JsArray<JsNumber>,
    value: JsArray<JsNumber>,
): JsAny =
    js("({ type: 'put', storeName, key, value })")

private fun createDeleteOperation(
    storeName: String,
    key: JsArray<JsNumber>,
): JsAny =
    js("({ type: 'delete', storeName, key })")

private fun writeIndexedDbBatch(
    database: JsAny,
    operations: JsArray<JsAny>,
    directory: JsString?,
    revisionKey: JsArray<JsNumber>?,
    leaseStoreName: String,
    lockName: String,
    leaseOwnerId: JsString?,
    onSuccess: (Boolean, JsAny?) -> Unit,
    onError: (String, Boolean) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        let transaction;
        let done = false;
        let proof;
        const succeed = () => {
            if (!done) {
                done = true;
                const result = proof?.result;
                onSuccess(result == null, revisionKey !== null && result?.length === 16 ? result : null);
            }
        };
        const fail = (message, leaseLost = false) => {
            if (!done) {
                done = true;
                onError(message, leaseLost);
            }
        };
        try {
            const storeNames = [...new Set(Array.from(operations, operation => operation.storeName))].sort();
            if (leaseOwnerId !== null) {
                storeNames.push(leaseStoreName);
                storeNames.sort();
            }
            transaction = database.transaction(storeNames, "readwrite");
            onCancel(() => { try { transaction.abort(); } catch (_) {} });
            transaction.oncomplete = () => succeed();
            transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB transaction failed");
            transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB transaction aborted");

            const queueOperations = () => {
                if (directory !== null) {
                    proof = revisionKey === null
                        ? transaction.objectStore(directory).openKeyCursor()
                        : transaction.objectStore("meta").get(revisionKey);
                }
                for (let index = 0; index < operations.length; index++) {
                    const operation = operations[index];
                    const store = transaction.objectStore(operation.storeName);
                    if (operation.type === "put") {
                        store.put(operation.value, operation.key);
                    } else {
                        store.delete(operation.key);
                    }
                }
            };

            if (leaseOwnerId === null) {
                queueOperations();
            } else {
                const leaseRequest = transaction.objectStore(leaseStoreName).get(lockName);
                leaseRequest.onsuccess = () => {
                    const lease = leaseRequest.result;
                    if (!lease || lease.ownerId !== leaseOwnerId || lease.expiresAt <= Date.now()) {
                        fail("Lost IndexedDB write lease", true);
                        try { transaction.abort(); } catch (_) {}
                    } else {
                        try {
                            queueOperations();
                        } catch (error) {
                            try { transaction.abort(); } catch (_) {}
                            fail(error?.message ?? "IndexedDB batch failed");
                        }
                    }
                };
                leaseRequest.onerror = () => {
                    fail(leaseRequest.error?.message ?? "IndexedDB write lease check failed");
                    try { transaction.abort(); } catch (_) {}
                };
            }
        } catch (error) {
            try {
                transaction?.abort();
            } catch (_) {
            }
            fail(error?.message ?? "IndexedDB batch failed");
        }
        """
    )
}

private fun probeIndexedDbKeys(
    database: JsAny,
    stores: JsArray<JsString>,
    start: JsArray<JsNumber>?,
    endExclusive: JsArray<JsNumber>?,
    onSuccess: (Boolean) -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        const range = start == null
            ? (endExclusive == null ? null : globalThis.IDBKeyRange.upperBound(endExclusive, true))
            : (endExclusive == null ? globalThis.IDBKeyRange.lowerBound(start)
                : globalThis.IDBKeyRange.bound(start, endExclusive, false, true));
        const transaction = database.transaction(stores, "readonly");
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        let found = false;
        transaction.oncomplete = () => onSuccess(found);
        transaction.onabort = () => onError(transaction.error?.message ?? "IndexedDB presence check aborted");
        for (const store of stores) {
            const objectStore = transaction.objectStore(store);
            const request = range === null ? objectStore.getAllKeys(null, 1) : objectStore.getKey(range);
            request.onsuccess = () => {
                if (range === null ? request.result.length !== 0 : request.result !== undefined) found = true;
            };
        }
        """
    )
}

private fun indexedDbProbeRange(start: JsAny, endExclusive: JsAny?): JsAny =
    js("endExclusive == null ? IDBKeyRange.lowerBound(start) : IDBKeyRange.bound(start, endExclusive, false, true)")

private fun probeIndexedDbKeyBatch(
    database: JsAny,
    stores: JsArray<JsString>,
    queries: JsArray<JsAny>,
    onFound: (Int) -> Unit,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        const transaction = database.transaction(stores, "readonly");
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        transaction.oncomplete = onSuccess;
        transaction.onabort = () => onError(transaction.error?.message ?? "IndexedDB batch presence check aborted");
        const sources = stores.map(store => transaction.objectStore(store));
        queries.forEach((query, index) => {
            for (const source of sources) {
                const request = source.getKey(query);
                request.onsuccess = () => { if (request.result !== undefined) onFound(index); };
            }
        });
        """
    )
}

private fun supportsReverseBulkRead(): Boolean =
    js("typeof globalThis.IDBObjectStore === 'function' && typeof globalThis.IDBObjectStore.prototype.getAllRecords === 'function'")

private fun readIndexedDbShortLogWindows(
    database: JsAny,
    changeStore: String,
    indexStore: String,
    keys: JsArray<JsArray<JsNumber>>,
    starts: JsArray<JsArray<JsNumber>>,
    ends: JsArray<JsArray<JsNumber>>,
    onSuccess: (JsArray<JsAny?>) -> Unit,
    onError: () -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js("""
        const transaction = database.transaction([changeStore,indexStore], "readonly");
        const log = transaction.objectStore(changeStore);
        const index = transaction.objectStore(indexStore);
        const result = (() => {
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
        })();
        transaction.oncomplete = () => onSuccess(result());
        transaction.onabort = () => onError();
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
    """)
}

// Read each log row and its evidence in the same transaction before advancing.
private fun historyCursor(): JsAny = js("""(transaction, log, range, limit, indexName, recordKey, rowSize, remaining) => {
        const rows = [];
        const copies = recordKey == null ? null : [];
        const index = copies == null ? null : transaction.objectStore(indexName);
        const request = transaction.objectStore(log).openCursor(range, "prev");
        request.onsuccess = () => {
            const cursor = request.result;
            if (cursor == null) return;
            const key = cursor.key;
            const value = cursor.value;
            rows.push([key, value]);
            remaining -= key.length + value.length;
            const advance = copy => {
                if (copies != null) copies.push(copy);
                if (copy != null) remaining -= copy.length;
                if (rows.length < limit && remaining > 0) cursor.continue();
            };
            if (index == null || key.length !== rowSize) {
                advance(null);
            } else {
                const probe = index.get(key.slice(-8).map(byte => 255 - byte).concat(recordKey));
                probe.onsuccess = () => advance(probe.result == null ? null : probe.result);
            }
        };
        return { rows: rows, copies: copies };
    }""")

private fun readIndexedDbHistoryLog(
    readPage: JsAny,
    byteLimit: Int,
    database: JsAny,
    changeStore: String,
    indexStore: String,
    start: JsArray<JsNumber>,
    end: JsArray<JsNumber>,
    includeEnd: Boolean,
    limit: Int,
    recordKey: JsArray<JsNumber>,
    rowSize: Int,
    onSuccess: (JsArray<JsAny>, JsArray<JsAny?>?) -> Unit,
    onError: () -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js("""
        const transaction = database.transaction([changeStore, indexStore], "readonly");
        const page = readPage(transaction, changeStore, IDBKeyRange.bound(start, end, false, !includeEnd),
            limit, indexStore, recordKey, rowSize, byteLimit);
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        transaction.oncomplete = () => onSuccess(page.rows, page.copies);
        transaction.onabort = () => onError();
    """)
}

private fun readIndexedDbHistoryPage(
    readPage: JsAny,
    byteLimit: Int,
    database: JsAny,
    snapshotStore: String,
    changeStore: String,
    schemaKey: JsArray<JsNumber>,
    revisionKey: JsArray<JsNumber>,
    snapshotStart: JsArray<JsNumber>,
    snapshotEnd: JsArray<JsNumber>?,
    changesStart: JsArray<JsNumber>,
    changesEnd: JsArray<JsNumber>,
    limit: Int,
    indexStore: String,
    recordKey: JsArray<JsNumber>?,
    rowSize: Int,
    onSuccess: (JsAny?, JsAny?, JsAny?, JsAny?, JsArray<JsAny>, JsArray<JsAny>?, JsArray<JsAny?>?) -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        const names = ["meta", snapshotStore, changeStore];
        if (recordKey !== null) names.push(indexStore);
        const transaction = database.transaction(names, "readonly");
        const meta = transaction.objectStore("meta");
        const schema = meta.get(schemaKey);
        const revision = meta.get(revisionKey);
        const anchorRange = snapshotEnd == null ? IDBKeyRange.lowerBound(snapshotStart)
            : IDBKeyRange.bound(snapshotStart, snapshotEnd, false, true);
        const snapshots = transaction.objectStore(snapshotStore);
        const anchor = snapshots.openCursor(anchorRange);
        const keys = snapshots.getAllKeys(anchorRange, limit);
        const page = readPage(transaction, changeStore, IDBKeyRange.bound(changesStart, changesEnd),
            limit, indexStore, recordKey, rowSize, byteLimit);
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        transaction.oncomplete = () => onSuccess(schema.result ?? null, revision.result ?? null,
            anchor.result?.key ?? null, anchor.result?.value ?? null,
            page.rows, keys.result.length < limit ? keys.result : null, page.copies);
        transaction.onabort = () => onError(transaction.error?.message ?? "IndexedDB history page read aborted");
        """
    )
}

private fun readIndexedDbBackupSnapshotPair(
    database: JsAny,
    historic: String,
    current: String,
    schemaKey: JsArray<JsNumber>,
    creationKey: JsArray<JsNumber>,
    recordKey: JsArray<JsNumber>,
    onSuccess: (JsAny?, JsAny?, JsAny?) -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js("""
        const transaction = database.transaction(["meta",historic,current], "readonly");
        const schema = transaction.objectStore("meta").get(schemaKey);
        const creation = transaction.objectStore(historic).get(creationKey);
        const head = transaction.objectStore(current).get(recordKey);
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        transaction.oncomplete = () => onSuccess(schema.result ?? null, creation.result ?? null, head.result ?? null);
        transaction.onabort = () => onError(transaction.error?.message ?? "IndexedDB backup snapshot read aborted");
    """)
}

private fun readIndexedDbSchemaAndFirstRow(
    database: JsAny,
    store: String,
    schemaKey: JsArray<JsNumber>,
    start: JsArray<JsNumber>,
    endExclusive: JsArray<JsNumber>?,
    onSuccess: (JsAny?, JsAny?, JsAny?) -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        const transaction = database.transaction(["meta", store], "readonly");
        const schema = transaction.objectStore("meta").get(schemaKey);
        const range = endExclusive == null ? IDBKeyRange.lowerBound(start) : IDBKeyRange.bound(start, endExclusive, false, true);
        const cursor = transaction.objectStore(store).openCursor(range);
        let key = null;
        let value = null;
        cursor.onsuccess = () => {
            key = cursor.result?.key ?? null;
            value = cursor.result?.value ?? null;
        };
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        transaction.oncomplete = () => onSuccess(schema.result ?? null, key, value);
        transaction.onabort = () => onError(transaction.error?.message ?? "IndexedDB schema range read aborted");
        """
    )
}

private fun readIndexedDbAddTarget(
    database: JsAny,
    directory: String,
    tombstones: String,
    primary: JsArray<JsString>,
    key: JsArray<JsNumber>,
    start: JsArray<JsNumber>,
    endExclusive: JsArray<JsNumber>?,
    onSuccess: (JsAny?, JsAny?, Boolean) -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        const transaction = database.transaction([directory, tombstones, ...primary], "readonly");
        const record = transaction.objectStore(directory).get(key);
        const tombstone = transaction.objectStore(tombstones).get(key);
        let hasPrimaryRows = false;
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        transaction.onabort = () => onError(transaction.error?.message ?? "IndexedDB add-target read aborted");
        transaction.oncomplete = () => onSuccess(record.result ?? null, tombstone.result ?? null, hasPrimaryRows);
        record.onsuccess = () => {
            if (record.result != null) return;
            const range = endExclusive == null ? globalThis.IDBKeyRange.lowerBound(start)
                : globalThis.IDBKeyRange.bound(start, endExclusive, false, true);
            for (const store of primary) {
                const probe = transaction.objectStore(store).getKey(range);
                probe.onsuccess = () => { if (probe.result !== undefined) hasPrimaryRows = true; };
            }
        };
        """
    )
}

private fun readIndexedDbJournalPrunePrefix(
    database: JsAny,
    storeName: String,
    acknowledgedThrough: JsArray<JsNumber>?,
    retentionLimit: Int,
    onSuccess: (JsArray<JsAny>, Int) -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        let done = false;
        let keys = [];
        let remaining = 0;
        const transaction = database.transaction([storeName], "readonly");
        const fail = message => { if (!done) { done = true; onError(message); } };
        onCancel(() => { done = true; try { transaction.abort(); } catch (_) {} });
        transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB journal prefix read aborted");
        transaction.oncomplete = () => { if (!done) { done = true; onSuccess(keys, remaining); } };
        const store = transaction.objectStore(storeName);
        const total = store.count();
        const acknowledged = acknowledgedThrough === null ? null : store.count(globalThis.IDBKeyRange.upperBound(acknowledgedThrough));
        (acknowledged ?? total).onsuccess = () => {
            const limit = Math.max(acknowledged?.result ?? 0, total.result - retentionLimit);
            remaining = total.result - limit;
            if (limit > 0) {
                const request = store.getAllKeys(undefined, limit);
                request.onsuccess = () => { keys = request.result; };
            }
        };
        """
    )
}

private fun getIndexedDbKeys(
    database: JsAny,
    storeName: String,
    startKey: JsArray<JsNumber>?,
    endKey: JsArray<JsNumber>?,
    includeStart: Boolean,
    limit: Int,
    onSuccess: (JsArray<JsAny>) -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        let done = false;
        const transaction = database.transaction([storeName], "readonly");
        const fail = message => { if (!done) { done = true; onError(message); } };
        onCancel(() => { done = true; try { transaction.abort(); } catch (_) {} });
        let range;
        if (startKey !== null && endKey !== null) {
            range = globalThis.IDBKeyRange.bound(startKey, endKey, !includeStart);
        } else if (startKey !== null) {
            range = globalThis.IDBKeyRange.lowerBound(startKey, !includeStart);
        } else if (endKey !== null) {
            range = globalThis.IDBKeyRange.upperBound(endKey);
        }
        const store = transaction.objectStore(storeName);
        const request = limit === 0 ? store.getAllKeys(range) : store.getAllKeys(range, limit);
        request.onsuccess = () => { if (!done) { done = true; onSuccess(request.result); } };
        request.onerror = () => fail(request.error?.message ?? "IndexedDB key read failed");
        transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB key read failed");
        transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB key read aborted");
        """
    )
}

private fun getIndexedDbValues(
    database: JsAny,
    storeName: String,
    keys: JsArray<JsArray<JsNumber>>,
    leadingStore: JsString?,
    bounded: Boolean,
    onValue: (Int, JsAny?) -> Boolean,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        let done = false;
        const transaction = database.transaction(leadingStore != null ? [leadingStore, storeName] : [storeName], "readonly");
        const fail = message => { if (!done) { done = true; onError(message); } };
        onCancel(() => { done = true; try { transaction.abort(); } catch (_) {} });
        transaction.oncomplete = () => { if (!done) { done = true; onSuccess(); } };
        transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB batch read failed");
        transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB batch read aborted");
        const store = transaction.objectStore(storeName);
        const read = (key, index) => {
            const source = leadingStore != null && index === 0 ? transaction.objectStore(leadingStore) : store;
            const request = source.get(key);
            request.onsuccess = () => {
                if (!done && onValue(index, request.result ?? null) && bounded && index + 1 < keys.length) {
                    read(keys[index + 1], index + 1);
                }
            };
            request.onerror = () => fail(request.error?.message ?? "IndexedDB batch get failed");
        };
        if (bounded) read(keys[0], 0); else keys.forEach(read);
        """
    )
}

private fun getIndexedDbValue(
    database: JsAny,
    storeName: String,
    key: JsArray<JsNumber>,
    onSuccess: (JsAny?) -> Unit,
    onError: (String) -> Unit,
) {
    js(
        """
        let done = false;
        const succeed = (value) => {
            if (!done) {
                done = true;
                onSuccess(value);
            }
        };
        const fail = (message) => {
            if (!done) {
                done = true;
                onError(message);
            }
        };
        const transaction = database.transaction([storeName], "readonly");
        const request = transaction.objectStore(storeName).get(key);
        request.onsuccess = () => succeed(request.result ?? null);
        request.onerror = () => fail(request.error?.message ?? "IndexedDB get failed");
        transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB transaction failed");
        transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB transaction aborted");
        """
    )
}

private fun putIndexedDbValue(
    database: JsAny,
    storeName: String,
    key: JsArray<JsNumber>,
    value: JsArray<JsNumber>,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        let done = false;
        const succeed = () => {
            if (!done) {
                done = true;
                onSuccess();
            }
        };
        const fail = (message) => {
            if (!done) {
                done = true;
                onError(message);
            }
        };
        const transaction = database.transaction([storeName], "readwrite");
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        const request = transaction.objectStore(storeName).put(value, key);
        request.onerror = () => fail(request.error?.message ?? "IndexedDB put failed");
        transaction.oncomplete = () => succeed();
        transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB transaction failed");
        transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB transaction aborted");
        """
    )
}

private fun deleteIndexedDbValue(
    database: JsAny,
    storeName: String,
    key: JsArray<JsNumber>,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
    onCancel: ((() -> Unit) -> Unit),
) {
    js(
        """
        let done = false;
        const succeed = () => {
            if (!done) {
                done = true;
                onSuccess();
            }
        };
        const fail = (message) => {
            if (!done) {
                done = true;
                onError(message);
            }
        };
        const transaction = database.transaction([storeName], "readwrite");
        onCancel(() => { try { transaction.abort(); } catch (_) {} });
        const request = transaction.objectStore(storeName).delete(key);
        request.onerror = () => fail(request.error?.message ?? "IndexedDB delete failed");
        transaction.oncomplete = () => succeed();
        transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB transaction failed");
        transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB transaction aborted");
        """
    )
}

private fun scanIndexedDbValues(
    database: JsAny,
    storeName: String,
    startKey: JsArray<JsNumber>?,
    includeStart: Boolean,
    endKey: JsArray<JsNumber>?,
    includeEnd: Boolean,
    reverse: Boolean,
    limit: Int,
    byteLimit: Int,
    revisionKey: JsArray<JsNumber>?,
    measuredCount: (JsAny?) -> Int,
    onSuccess: (JsArray<JsAny>) -> Unit,
    onError: (String) -> Unit,
): () -> Unit {
    js(
        """
        let done = false;
        let cancelled = false;
        const succeed = (rows) => {
            if (!done) {
                done = true;
                onSuccess(rows);
            }
        };
        const fail = (message) => {
            if (!done) {
                done = true;
                onError(message);
            }
        };
        const transaction = database.transaction(revisionKey === null ? [storeName] : [storeName, "meta"], "readonly");
        const cancel = () => {
            cancelled = true;
            if (!done) {
                done = true;
                try {
                    transaction.abort();
                } catch (_) {
                    // The transaction may already be complete or inactive.
                }
            }
        };
        const store = transaction.objectStore(storeName);
        let range = null;
        if (startKey !== null && endKey !== null) {
            range = globalThis.IDBKeyRange.bound(startKey, endKey, !includeStart, !includeEnd);
        } else if (startKey !== null) {
            range = globalThis.IDBKeyRange.lowerBound(startKey, !includeStart);
        } else if (endKey !== null) {
            range = globalThis.IDBKeyRange.upperBound(endKey, !includeEnd);
        }

        if (byteLimit === 0 && reverse && limit > 1 && limit <= 256 && typeof store.getAllRecords === "function") {
            const request = store.getAllRecords({ query: range ?? undefined, count: limit, direction: "prev" });
            transaction.oncomplete = () => {
                if (!cancelled) succeed(request.result.map(record => [record.key, record.value]));
            };
            transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB bulk record scan aborted");
            return cancel;
        }
        if (byteLimit === 0 && !reverse && limit > 1 && limit <= 256) {
            let keys = null;
            let values = null;
            const keysRequest = store.getAllKeys(range === null ? undefined : range, limit);
            const valuesRequest = store.getAll(range === null ? undefined : range, limit);
            keysRequest.onsuccess = () => { keys = keysRequest.result; };
            valuesRequest.onsuccess = () => { values = valuesRequest.result; };
            keysRequest.onerror = () => fail(keysRequest.error?.message ?? "IndexedDB bulk key scan failed");
            valuesRequest.onerror = () => fail(valuesRequest.error?.message ?? "IndexedDB bulk value scan failed");
            transaction.oncomplete = () => {
                if (!cancelled) succeed(keys.map((key, index) => [key, values[index]]));
            };
            transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB bulk scan failed");
            transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB bulk scan aborted");
            return cancel;
        }
        const readCursor = () => {
            let remainingBytes = byteLimit || Infinity;
            const rows = [];
            const request = store.openCursor(range === null ? undefined : range, reverse ? "prev" : "next");
            request.onsuccess = () => {
                if (cancelled) {
                    cancel();
                    return;
                }
                const cursor = request.result;
                if (cursor) {
                    rows.push([cursor.key, cursor.value]);
                    remainingBytes -= cursor.key.length + cursor.value.length;
                    if (rows.length < limit && remainingBytes > 0) {
                        cursor.continue();
                        return;
                    }
                }
                succeed(rows);
            };
            request.onerror = () => fail(request.error?.message ?? "IndexedDB cursor failed");
        };
        if (revisionKey === null || typeof store.getAllRecords !== "function") {
            readCursor();
        } else {
            const revision = transaction.objectStore("meta").get(revisionKey);
            revision.onsuccess = () => {
                if (done) return;
                const count = measuredCount(revision.result?.length === 16 ? revision.result : null);
                if (count === 0) return readCursor();
                const bulk = store.getAllRecords({ query: range ?? undefined, count, direction: reverse ? "prev" : "next" });
                bulk.onsuccess = () => {
                    if (done) return;
                    const rows = [];
                    let remaining = byteLimit;
                    for (const record of bulk.result) {
                        rows.push([record.key, record.value]);
                        remaining -= record.key.length + record.value.length;
                        if (remaining <= 0) break;
                    }
                    if (rows.length === count && rows.length < limit && remaining > 0) {
                        readCursor();
                    } else succeed(rows);
                };
            };
        }
        transaction.onerror = () => fail(transaction.error?.message ?? "IndexedDB transaction failed");
        transaction.onabort = () => fail(transaction.error?.message ?? "IndexedDB transaction aborted");
        return cancel;
        """
    )
}

private suspend fun <T> withBrowserWriteLock(
    database: JsAny,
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
    database: JsAny,
    lockName: String,
    ownerId: String,
): Boolean = awaitLeaseTransaction(
    start = { onComplete, onError, onCancel ->
        acquireOrRenewWriteLease(
            database,
            writeLeaseStoreName,
            lockName,
            ownerId,
            true,
            writeLeaseDurationMillis,
            onComplete,
            onError,
            onCancel,
            indexedDbLeaseAcquisitionHandoffHook,
        )
    },
    onLateAcquire = {
        try {
            releaseIndexedDbWriteLease(database, writeLeaseStoreName, lockName, ownerId, {}, {})
        } catch (_: Throwable) {
            // Best effort: cancellation may close the database concurrently.
        }
    },
)

private suspend fun renewWriteLease(
    database: JsAny,
    lockName: String,
    ownerId: String,
): Boolean = awaitLeaseTransaction(
    start = { onComplete, onError, onCancel ->
        acquireOrRenewWriteLease(
            database,
            writeLeaseStoreName,
            lockName,
            ownerId,
            false,
            writeLeaseDurationMillis,
            onComplete,
            onError,
            onCancel,
            indexedDbLeaseAcquisitionHandoffHook,
        )
    },
)

private fun acquireOrRenewWriteLease(
    database: JsAny,
    leaseStoreName: String,
    lockName: String,
    ownerId: String,
    allowExpiredOwner: Boolean,
    leaseDurationMillis: Int,
    onComplete: (Boolean) -> Unit,
    onError: (String) -> Unit,
    onCancel: (() -> Unit) -> Unit,
    handoffHook: (() -> Unit)?,
): Unit {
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
                    fail(error?.message ?? "IndexedDB write lease update failed");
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
            transaction.error?.message ?? "IndexedDB write lease transaction failed"
        );
        transaction.onabort = () => fail(
            transaction.error?.message ?? "IndexedDB write lease transaction aborted"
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
    database: JsAny,
    lockName: String,
    ownerId: String,
): Unit = suspendCancellableCoroutine { continuation ->
    releaseIndexedDbWriteLease(
        database,
        writeLeaseStoreName,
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
    database: JsAny,
    leaseStoreName: String,
    lockName: String,
    ownerId: String,
    onComplete: () -> Unit,
    onError: (String) -> Unit,
): Unit {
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
                    fail(error?.message ?? "IndexedDB write lease release failed");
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
            transaction.error?.message ?? "IndexedDB write lease release failed"
        );
        transaction.onabort = () => fail(
            transaction.error?.message ?? "IndexedDB write lease release aborted"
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
    createLeaseOwnerIdJs().toString()

private fun createLeaseOwnerIdJs(): JsString =
    js("Date.now().toString(36) + '-' + Math.random().toString(36).slice(2)")

private fun currentTimeMillis(): Double = js("Date.now()")

private fun writeLeaseChannelName(databaseName: String): String =
    "maryk-indexeddb-lease:$databaseName"

private fun committedUpdateChannelName(databaseName: String): String =
    "maryk-indexeddb-updates:$databaseName"

private fun openCommittedUpdateChannel(channelName: String, senderId: String, listener: () -> Unit): JsAny? = js(
    """
    (function() {
        if (typeof BroadcastChannel !== "function") return null;
        const channel = new BroadcastChannel(channelName);
        channel.onmessage = event => { if (event.data !== senderId) listener(); };
        return channel;
    })()
    """
)

private fun closeCommittedUpdateChannel(channel: JsAny) {
    js("channel.close();")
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
    )

private fun requestWebLock(
    lockName: String,
    onAcquired: (JsAny) -> Unit,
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

private fun releaseWebLock(release: JsAny) {
    js("release();")
}

private fun closeIndexedDb(database: JsAny) {
    js("database.close();")
}
