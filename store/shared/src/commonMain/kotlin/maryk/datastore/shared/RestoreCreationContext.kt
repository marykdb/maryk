package maryk.datastore.shared

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key as RecordKey
import maryk.datastore.shared.updates.Update

/** Creation metadata that state import preserves independently of the replay revision. */
class RestoreCreationContext(private val request: RestoreVersionRequest) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RestoreCreationContext>

    fun firstVersion(model: IsRootDataModel, key: RecordKey<IsRootDataModel>, version: ULong): ULong =
        if (model == request.dataModel) request.stateCreationVersions[key] ?: version else version

    fun <DM : IsRootDataModel> withCreationVersion(update: Update<DM>): Update<DM> {
        if (update !is Update.Addition) return update
        val firstVersion = firstVersion(update.dataModel, update.key, update.version)
        if (firstVersion == update.firstVersion) return update
        return Update.Addition(update.dataModel, update.key, update.version, update.values, update.isDeleted, firstVersion)
    }
}
