package maryk.datastore.shared.updates

import maryk.core.exceptions.StorageException

/** A subscription lost updates and must be reopened from a fresh snapshot. */
open class UpdateStreamGapException(
    message: String = "Subscription missed updates. Resubscribe to obtain a fresh snapshot.",
    cause: Throwable? = null,
) : StorageException(message, cause)
