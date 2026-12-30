package maryk.sync

import kotlin.coroutines.cancellation.CancellationException
import maryk.service.AccessDenied

/**
 * Follow a server-owned revision. A cancelled request can still return a late HTTP result.
 * Always check ownership before publishing, waiting for another revision or retrying.
 */
suspend fun <T, R> followSnapshots(
    current: () -> Boolean,
    load: suspend () -> T,
    publish: (T) -> R,
    awaitChange: suspend (R) -> Unit,
    reconnect: suspend (Throwable) -> Boolean
) {
    while (current()) {
        try {
            val page = load()
            if (!current()) return
            val revision = publish(page)
            if (!current()) return
            awaitChange(revision)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (denied: AccessDenied) {
            // A revoked grant is terminal. A network reconnect cannot restore permission.
            throw denied
        } catch (failure: Throwable) {
            if (!current() || !reconnect(failure)) return
        }
    }
}
