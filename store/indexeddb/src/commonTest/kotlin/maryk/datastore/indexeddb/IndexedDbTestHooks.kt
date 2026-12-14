package maryk.datastore.indexeddb

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** JS Number containers may canonicalize NaNs before datastore code receives them. */
internal expect fun supportsDistinctNaNPayloadsForTests(): Boolean

internal expect suspend fun installIndexedDbForTests()

internal suspend fun deleteTestDatabase(databaseName: String) = suspendCoroutine<Unit> { continuation ->
    deleteTestDatabase(
        databaseName,
        onSuccess = { continuation.resume(Unit) },
        onError = { continuation.resumeWithException(IllegalStateException(it)) },
    )
}

internal expect fun deleteTestDatabase(databaseName: String, onSuccess: () -> Unit, onError: (String) -> Unit)

internal expect suspend fun upgradeNativeIndexedDbForTests(databaseName: String)

private val webLocksTestMutex = Mutex()

internal suspend fun <T> withoutWebLocks(block: suspend () -> T): T = webLocksTestMutex.withLock {
    withoutWebLocksPlatform(block)
}

internal expect suspend fun <T> withoutWebLocksPlatform(block: suspend () -> T): T

internal suspend fun <T> withThrowingWebLocks(block: suspend () -> T): T = webLocksTestMutex.withLock {
    withThrowingWebLocksPlatform(block)
}

internal expect suspend fun <T> withThrowingWebLocksPlatform(block: suspend () -> T): T

internal expect fun webLocksAvailableForTests(): Boolean

internal expect suspend fun <T> withFixedWallClockForTests(
    epochMillis: Double,
    block: suspend () -> T,
): T

internal expect suspend fun <T> withoutBroadcastChannelForTests(block: suspend () -> T): T

internal expect fun setLeaseAcquisitionHandoffHookForTests(hook: (() -> Unit)?)

internal expect fun setOpenResumeHookForTests(hook: (() -> Unit)?)

internal expect fun installCursorContinueHookForTests(hook: () -> Unit): () -> Int

/** Throws from native request queuing. Returns null when the native object-store API is unavailable. */
internal expect fun installReceiptQueueFailureForTests(databaseName: String, message: String): (() -> Boolean)?

/** Restores native posting and returns which hint channels threw (lease = 1, updates = 2). */
internal expect fun installBroadcastPostFailureForTests(databaseName: String): (() -> Int)?
