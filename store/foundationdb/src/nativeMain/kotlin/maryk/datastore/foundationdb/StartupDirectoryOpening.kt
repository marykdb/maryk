package maryk.datastore.foundationdb

// Native createOrOpen checks that a directory layer is writable even when the directory exists.
internal actual val requiresWritableStartupDirectoryCheck: Boolean = true
