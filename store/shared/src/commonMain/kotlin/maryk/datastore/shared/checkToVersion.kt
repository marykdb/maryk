package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.query.requests.IsFetchRequest
import maryk.core.query.requests.IsUpdatesRequest
import maryk.datastore.shared.updates.QueryCheckpoint
import maryk.datastore.shared.updates.RecordRevision

/**
 * Checks if toVersion is allowed on request. It is only allowed if [keepAllVersions] is true.
 * Otherwise, a request exception is thrown
 */
fun IsFetchRequest<*, *>.checkToVersion(keepAllVersions: Boolean) {
    if (!keepAllVersions && this.toVersion != null) {
        throw RequestException("Cannot use toVersion on a table which has keepAllVersions set to false")
    }
}

/** Preserve the caller's last processed revision even if the result window shrinks. */
fun IsUpdatesRequest<*, *>.responseCheckpoint(observedVersion: ULong): ULong =
    QueryCheckpoint.forResponse(RecordRevision(observedVersion), fromVersion, toVersion).value
