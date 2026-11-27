package maryk.datastore.memory.processors

import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.requests.GetUpdatesRequest
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.memory.IsStoreFetcher
import maryk.datastore.shared.StoreAction
import maryk.datastore.shared.checkMaxVersions
import maryk.datastore.shared.checkToVersion
import maryk.datastore.shared.responseCheckpoint
import maryk.datastore.shared.sortChronologicalUpdates
import maryk.datastore.shared.updates.appendPointOpening

internal typealias GetUpdatesStoreAction<DM> = StoreAction<DM, GetUpdatesRequest<DM>, UpdatesResponse<DM>>
internal typealias AnyGetUpdatesStoreAction = GetUpdatesStoreAction<IsRootDataModel>

/** Processes a GetUpdatesRequest in a [storeAction] into a dataStore from [dataStoreFetcher] */
internal fun <DM : IsRootDataModel> processGetUpdatesRequest(
    storeAction: GetUpdatesStoreAction<DM>,
    dataStoreFetcher: IsStoreFetcher<DM>
) {
    val getRequest = storeAction.request

    val dataStore = dataStoreFetcher.invoke(getRequest.dataModel)

    getRequest.checkToVersion(dataStore.keepAllVersions)
    getRequest.checkMaxVersions(dataStore.keepAllVersions)
    val toVersion = getRequest.toVersion?.let(::HLC)
    val recordFetcher = createStoreRecordFetcher(dataStoreFetcher, toVersion)

    val expectedSize = getRequest.keys.size.coerceAtLeast(4)
    val matchingKeys = ArrayList<Key<DM>>(expectedSize)
    val updates = ArrayList<IsUpdateResponse<DM>>(expectedSize + 1)
    val viewRows = ArrayList<ValuesWithMetaData<DM>>(expectedSize)
    var lastResponseVersion = 0uL
    var insertionIndex = -1
    val includeHardDeletes = getRequest.where == null && getRequest.fromVersion > 0uL

    for (key in getRequest.keys.distinct()) {
        val records = dataStore.getRecordHistoryByKey(key.bytes, toVersion)
        val record = records.lastOrNull()
        var pointDeletion: ULong? = null
        if (includeHardDeletes && (record == null || record.firstVersion.timestamp > getRequest.fromVersion)) {
            val upper = minOf(getRequest.toVersion ?: ULong.MAX_VALUE, record?.firstVersion?.timestamp?.minus(1uL) ?: ULong.MAX_VALUE)
            dataStore.retainedHardDelete(key, getRequest.fromVersion, upper)?.let { version ->
                pointDeletion = version
                updates += RemovalUpdate(key, version, HardDelete)
                lastResponseVersion = maxOf(lastResponseVersion, version)
            }
        }
        if (record == null) continue

        if (getRequest.shouldBeFiltered(record, toVersion, recordFetcher)) {
            continue
        }

        insertionIndex++

        matchingKeys.add(record.key)
        for (version in dataStore.deletionsBetweenLifetimes(records, getRequest.fromVersion, getRequest.toVersion)) {
            if (version != pointDeletion) updates += RemovalUpdate(key, version, HardDelete)
        }

        val snapshot = getRequest.dataModel.recordToValueWithMeta(getRequest.select, toVersion, record)
            ?: throw StorageException("Missing primary record $key during point update read")
        viewRows += snapshot
        lastResponseVersion = maxOf(lastResponseVersion, snapshot.lastVersion)
        if (storeAction.isFlowSnapshotRead) continue

        getRequest.dataModel.recordHistoryToVersionedChanges(
            select = getRequest.select,
            fromVersion = getRequest.fromVersion,
            toVersion = getRequest.toVersion,
            maxVersions = getRequest.maxVersions,
            sortingKey = null,
            historyRecords = records,
            keepAllVersions = dataStore.keepAllVersions,
        ).forEach { (historyRecord, versionedChange) ->
            val changes = versionedChange.changes

            if (changes.contains(ObjectCreate)) {
                getRequest.dataModel.recordToValueWithMeta(
                    getRequest.select,
                    if (dataStore.keepAllVersions) HLC(versionedChange.version) else null,
                    historyRecord
                )?.let { valuesWithMeta ->
                    updates += AdditionUpdate(
                        key = historyRecord.key,
                        version = versionedChange.version,
                        firstVersion = valuesWithMeta.firstVersion,
                        insertionIndex = insertionIndex,
                        isDeleted = valuesWithMeta.isDeleted,
                        values = valuesWithMeta.values
                    )
                }
            } else {
                updates += ChangeUpdate(
                    key = historyRecord.key,
                    version = versionedChange.version,
                    index = insertionIndex,
                    changes = changes
                )
            }
        }
    }

    updates.sortChronologicalUpdates()

    lastResponseVersion = getRequest.responseCheckpoint(lastResponseVersion)
    if (storeAction.isFlowSnapshotRead) updates.appendPointOpening(viewRows, lastResponseVersion)

    updates.add(0,
        OrderedKeysUpdate(
            version = lastResponseVersion,
            keys = matchingKeys
        )
    )

    storeAction.response.complete(
        UpdatesResponse(
            dataModel = getRequest.dataModel,
            updates = updates,
            dataFetchType = FetchByKey,
            orderedView = if (storeAction.isFlowSnapshotRead) null else InitialValuesUpdate(lastResponseVersion, viewRows),
        )
    )
}
