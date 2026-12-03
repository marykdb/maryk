package maryk.datastore.rocksdb

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

internal actual fun awaitResourceClose(close: suspend () -> Unit) {
    var interrupted = Thread.interrupted()
    try {
        // Keep one close operation alive if runBlocking's waiting thread is interrupted.
        val closing = CoroutineScope(Dispatchers.Unconfined).async { close() }
        while (true) {
            val result = try {
                runBlocking { runCatching { closing.await() } }
            } catch (_: InterruptedException) {
                interrupted = true
                continue
            }
            result.getOrThrow()
            return
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}
