package maryk.datastore.shared

import maryk.core.exceptions.RequestException
import maryk.core.properties.types.Key
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalUpdate

internal const val FIRST_UNSAFE_UPDATE_VERSION = ULong.MAX_VALUE - 1uL

/** Reject update versions which cannot leave room for observation and a following mutation. */
fun requireSafeUpdateVersion(version: ULong) {
    if (version >= FIRST_UNSAFE_UPDATE_VERSION) {
        throw RequestException("Update version $version is too high to safely advance the store clock")
    }
}

/** Reject unsafe versions carried by an update envelope or its replay events. */
fun requireSafeUpdateVersion(update: IsUpdateResponse<*>) = validateUpdateVersions(update, envelopeIsSnapshot = false)

private fun validateUpdateVersions(update: IsUpdateResponse<*>, envelopeIsSnapshot: Boolean) {
    if (!envelopeIsSnapshot) requireSafeUpdateVersion(update.version)
    when (update) {
        is AdditionUpdate<*> -> requireSafeUpdateVersion(update.firstVersion)
        is InitialChangesUpdate<*> -> {
            val lastVersionByKey = mutableMapOf<Key<*>, ULong>()
            update.changes.forEach { objectChanges ->
                objectChanges.changes.forEach { versionedChanges ->
                    val version = versionedChanges.version
                    requireSafeUpdateVersion(version)
                    if (version > update.version) {
                        throw RequestException("Initial change version $version exceeds update version ${update.version}")
                    }
                    val previousVersion = lastVersionByKey.put(objectChanges.key, version)
                    if (previousVersion != null && version <= previousVersion) {
                        throw RequestException("Initial change versions for a record must be strictly increasing")
                    }
                }
            }
        }
    }
}

/** Validate identities, versions and resolved allocations before any record can be committed. */
internal fun UpdateResponse<*>.validateForReplication(envelopeIsSnapshot: Boolean = false) {
    validateFieldReferences()
    fun checkKey(key: Key<*>) {
        if (key.size != dataModel.Meta.keyByteSize) {
            throw RequestException("Invalid key byte length ${key.size}; expected ${dataModel.Meta.keyByteSize} for ${dataModel.Meta.name}")
        }
    }
    when (val event = update) {
        is AdditionUpdate -> checkKey(event.key)
        is ChangeUpdate -> checkKey(event.key)
        is RemovalUpdate -> checkKey(event.key)
        is InitialChangesUpdate -> event.changes.forEach { record ->
            checkKey(record.key)
            record.changes.forEach { validateReplicationChangeList(it.changes) }
        }
    }
    validateUpdateVersions(update, envelopeIsSnapshot)
}
