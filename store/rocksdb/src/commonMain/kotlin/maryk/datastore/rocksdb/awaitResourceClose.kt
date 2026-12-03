package maryk.datastore.rocksdb

/** Synchronous cleanup must finish even when its calling thread is interrupted. */
internal expect fun awaitResourceClose(close: suspend () -> Unit)
