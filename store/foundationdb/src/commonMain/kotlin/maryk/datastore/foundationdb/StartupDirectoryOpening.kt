package maryk.datastore.foundationdb

/** Whether existing-directory lookups need a separate write-compatibility check. */
internal expect val requiresWritableStartupDirectoryCheck: Boolean
