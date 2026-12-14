package maryk.datastore.shared

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Create a fresh private target and validate the completed restore before switching traffic.
 * [discard] owns cleanup (including close) on restore, validation or cancellation failure.
 * Once [publish] begins it owns the target even on error, since the switch may have succeeded.
 * Publication must be atomic and recoverable by the application.
 */
suspend fun <S : IsDataStore> restoreAndPublish(
    createIsolated: suspend () -> S,
    restore: suspend (S) -> DataStoreRestoreResult,
    validate: suspend (S, DataStoreRestoreResult) -> Unit,
    discard: suspend (S) -> Unit,
    publish: suspend (S) -> Unit,
): DataStoreRestoreResult {
    currentCoroutineContext().ensureActive()
    val target = createIsolated()
    val result = try {
        currentCoroutineContext().ensureActive()
        val restored = restore(target)
        currentCoroutineContext().ensureActive()
        validate(target, restored)
        currentCoroutineContext().ensureActive()
        restored
    } catch (failure: Throwable) {
        try {
            withContext(NonCancellable) { discard(target) }
        } catch (cleanup: Throwable) {
            if (cleanup !== failure) failure.addSuppressed(cleanup)
        }
        throw failure
    }
    withContext(NonCancellable) { publish(target) }
    return result
}
