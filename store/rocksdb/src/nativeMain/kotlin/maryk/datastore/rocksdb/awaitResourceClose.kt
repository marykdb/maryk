package maryk.datastore.rocksdb

import kotlinx.coroutines.runBlocking

internal actual fun awaitResourceClose(close: suspend () -> Unit) = runBlocking { close() }
