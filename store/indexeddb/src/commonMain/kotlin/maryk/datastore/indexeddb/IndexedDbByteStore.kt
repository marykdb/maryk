package maryk.datastore.indexeddb

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

interface IndexedDbByteStore {
    /**
     * Logical request scope.
     *
     * IndexedDB native transactions are active only while requests are queued in the
     * same browser task. The common datastore processor suspends between reads,
     * scans, validation, and write planning, so JS/Wasm wrappers cannot safely keep
     * one native transaction open for this whole block. Platform stores can still
     * use this scope for browser-level write serialization, then use native
     * transactions for individual reads/scans and atomic write batches.
     */
    suspend fun <T> transaction(
        storeNames: Set<String>,
        mode: IndexedDbTransactionMode,
        block: suspend (IndexedDbByteStore) -> T,
    ): T = block(this)

    suspend fun get(storeName: String, key: ByteArray): ByteArray?

    suspend fun put(storeName: String, key: ByteArray, value: ByteArray)

    suspend fun delete(storeName: String, key: ByteArray)

    /** Commit all queued writes in one native IndexedDB readwrite transaction where supported. */
    suspend fun writeBatch(operations: List<IndexedDbWriteOperation>) {
        for (operation in operations) {
            when (operation) {
                is IndexedDbWriteOperation.Delete -> delete(operation.storeName, operation.key)
                is IndexedDbWriteOperation.Put -> put(operation.storeName, operation.key, operation.value)
            }
        }
    }

    suspend fun scan(
        storeName: String,
        startKey: ByteArray? = null,
        includeStart: Boolean = true,
        endKey: ByteArray? = null,
        includeEnd: Boolean = true,
        reverse: Boolean = false,
        limit: UInt = UInt.MAX_VALUE,
    ): List<Pair<ByteArray, ByteArray>>

    /** Register a lightweight wake-up for commits made by another browser context. */
    fun setExternalCommitListener(listener: (() -> Unit)?) = Unit

    /** Wake other browser contexts after the durable commit journal was advanced. */
    fun signalCommittedUpdate() = Unit

    /** Stable random identity for this open browser context. */
    fun contextId(): String = ""

    /** Browser wall clock used only for expiring abandoned journal consumers. */
    fun currentEpochMillis(): ULong = 0uL

    suspend fun close()
}

internal interface IndexedDbLifecycleAware {
    fun setCloseListener(listener: (() -> Unit)?)
}

enum class IndexedDbTransactionMode {
    READONLY,
    READWRITE,
}

sealed interface IndexedDbWriteOperation {
    val storeName: String
    val key: ByteArray

    data class Put(
        override val storeName: String,
        override val key: ByteArray,
        val value: ByteArray,
    ) : IndexedDbWriteOperation

    data class Delete(
        override val storeName: String,
        override val key: ByteArray,
    ) : IndexedDbWriteOperation
}

suspend fun openIndexedDbByteStore(
    databaseName: String,
    objectStoreNames: Set<String>,
    version: Int = 1,
): IndexedDbByteStore = openPlatformIndexedDbByteStore(databaseName, objectStoreNames, version)

internal expect suspend fun openPlatformIndexedDbByteStore(
    databaseName: String,
    objectStoreNames: Set<String>,
    version: Int,
): IndexedDbByteStore

/** Includes retained object stores for models that are not configured on this open. */
internal expect fun IndexedDbByteStore.dataObjectStoreNames(): List<String>

/** Serialize all startup migrations before this store is exposed to callers. */
internal expect suspend fun <T> IndexedDbByteStore.withStartupWriteLock(
    block: suspend (IndexedDbByteStore) -> T,
): T

internal suspend fun <T> IndexedDbByteStore.withIndexedDbWriteContext(
    ownerId: String,
    block: suspend (IndexedDbByteStore) -> T,
): T = withContext(IndexedDbWriteContext(this, ownerId)) {
    block(this@withIndexedDbWriteContext)
}

internal suspend fun IndexedDbByteStore.currentIndexedDbWriteOwnerId(): String? =
    currentCoroutineContext()[IndexedDbWriteContext]
        ?.takeIf { it.store === this }
        ?.ownerId

private class IndexedDbWriteContext(
    val store: IndexedDbByteStore,
    val ownerId: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<IndexedDbWriteContext>
}
