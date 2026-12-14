package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.requests.IsGetRequest
import maryk.core.query.responses.IsDataResponse
import maryk.core.values.Values
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.updates.Update.Change

/** Update listener for get requests */
class UpdateListenerForGet<DM: IsRootDataModel, RP: IsDataResponse<DM>>(
    request: IsGetRequest<DM, RP>,
    response: RP
) : UpdateListener<DM, IsGetRequest<DM, RP>>(
    request,
    response
) {
    private val keyIndex = OrderedKeyIndex(request.keys, matchingKeys.value)

    internal override fun containsKey(key: Key<DM>): Boolean =
        if (matchingKeys.value.size <= 16) super.containsKey(key) else keyIndex.isPresent(key)

    override suspend fun process(
        update: Update<DM>,
        dataStore: IsDataStore
    ) {
        if (keyIndex.contains(update.key)) {
            update.process(this, dataStore, sendFlow)
        }
    }

    override fun addValues(key: Key<DM>, values: Values<DM>): Int? {
        if (!keyIndex.contains(key)) return null
        if (keyIndex.isPresent(key)) return matchingKeys.value.indexOf(key)
        keyIndex.add(key)
        matchingKeys.value = keyIndex.orderedPresentKeys()
        return matchingKeys.value.indexOf(key)
    }

    override fun removeKey(key: Key<DM>): Int = removeKey(key, allOccurrences = true).also { index ->
        if (index >= 0) keyIndex.remove(key)
    }

    override suspend fun changeOrder(
        change: Change<DM>,
        changedHandler: suspend (Int?, Boolean) -> Unit
    ) {
        matchingKeys.value.forEachIndexed { index, key ->
            if (key == change.key) changedHandler(index, false)
        }
    }
}

internal class OrderedKeyIndex<K>(
    requestedKeys: List<K>,
    presentKeys: List<K>,
) {
    // This immutable snapshot can also be published whenever all keys are present.
    private val requestedKeys = buildList(requestedKeys.size) { addAll(requestedKeys) }
    private val requested = requestedKeys.toHashSet()
    private val present = presentKeys.filterTo(mutableSetOf(), requested::contains)

    fun contains(key: K): Boolean = key in requested

    fun isPresent(key: K): Boolean = key in present

    fun add(key: K) {
        present += key
    }

    fun remove(key: K) {
        present -= key
    }

    fun orderedPresentKeys(): List<K> = when {
        present.isEmpty() -> emptyList()
        present.size == requested.size -> requestedKeys
        else -> requestedKeys.filterTo(ArrayList(present.size)) { it in present }
    }
}
