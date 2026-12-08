package maryk.datastore.shared

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges

private const val HISTORY_PAGE_SIZE = 1000u
private const val BOUNDED_HISTORY_PAGE_SIZE = 64u

/** A datastore read failed because the decoded rows exceeded its materialization budget. */
interface DataStoreReadBudgetExceeded

/** Read all retained changes for one lifetime, using the committed snapshot at creation. */
suspend fun IsDataStore.readCompleteRecordHistory(
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    toVersion: ULong? = null,
    maxHistoryVersions: UInt = DEFAULT_HISTORY_VERSIONS_PER_RECORD,
    allowSingleVersionFallback: Boolean = false,
): DataObjectVersionedChange<IsRootDataModel>? =
    readCompleteRecordHistory(model, key, toVersion, maxHistoryVersions, allowSingleVersionFallback, select = null)

/** Read a record's retained history within a serialized revision budget, in small pages. */
suspend fun IsDataStore.readCompleteRecordHistoryWithinByteLimit(
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    maxHistoryBytes: Int,
    toVersion: ULong? = null,
    maxHistoryVersions: UInt = DEFAULT_HISTORY_VERSIONS_PER_RECORD,
    allowSingleVersionFallback: Boolean = false,
): DataObjectVersionedChange<IsRootDataModel>? =
    readCompleteRecordHistory(model, key, toVersion, maxHistoryVersions, allowSingleVersionFallback,
        select = null, maxHistoryBytes = maxHistoryBytes)

internal suspend fun IsDataStore.readCompleteRecordHistory(
    model: IsRootDataModel,
    key: Key<IsRootDataModel>,
    toVersion: ULong?,
    maxHistoryVersions: UInt,
    allowSingleVersionFallback: Boolean = false,
    select: RootPropRefGraph<IsRootDataModel>?,
    fromVersion: ULong = 0uL,
    maxHistoryBytes: Int? = null,
    exactCreation: ValuesWithMetaData<IsRootDataModel>? = null,
): DataObjectVersionedChange<IsRootDataModel>? {
    require(maxHistoryVersions > 0u) { "History limit must be at least 1" }
    require(maxHistoryBytes == null || maxHistoryBytes > 0) { "History byte limit must be at least 1" }
    val newestFirst = mutableListOf<VersionedChanges>()
    val codec by lazy { RestoreCodec(mapOf(model.Meta.name to model)) }
    var sortingKey: Bytes? = null
    var upperVersion = toVersion
    var creationVersion: ULong? = null
    var maxPageSize = if (maxHistoryBytes == null) HISTORY_PAGE_SIZE else BOUNDED_HISTORY_PAGE_SIZE
    var pageSize = if (maxHistoryBytes == null) maxPageSize else 2u
    var expectedOverlap: VersionedChanges? = null
    val revisionSize = maxHistoryBytes?.let { codec.historyRevisionSizer(model.Meta.name) }
    var remainingBytes = maxHistoryBytes?.toLong() ?: Long.MAX_VALUE
    var largestRevision = 1L
    fun retain(change: VersionedChanges) {
        val size = revisionSize?.invoke(change) ?: return
        val framedSize = size.toLong() + 10 // Allow the enclosing field number and length.
        if (size < 0 || framedSize > remainingBytes) {
            throw RequestException("Record history for $key exceeds the configured byte limit of $maxHistoryBytes")
        }
        remainingBytes -= framedSize
        largestRevision = maxOf(largestRevision, framedSize)
    }

    while (true) {
        currentCoroutineContext().ensureActive()
        val response = try {
            execute(model.getChanges(key, fromVersion = fromVersion, toVersion = upperVersion, maxVersions = pageSize,
                select = select, filterSoftDeleted = false))
        } catch (error: Throwable) {
            error.rethrowIfFatal()
            if (error is DataStoreReadBudgetExceeded && pageSize > 2u) {
                // Keep the same inclusive cutoff and expected overlap on retry. A page
                // needs at least two slots to verify the overlap and still make progress.
                maxPageSize = (pageSize / 2u).coerceAtLeast(2u)
                pageSize = maxPageSize
                continue
            }
            if (!allowSingleVersionFallback || newestFirst.isNotEmpty() || pageSize == 1u) throw error
            pageSize = 1u
            continue
        }
        val entry = response.changes.singleOrNull()
        if (response.dataModel != model || response.changes.size > 1 || (entry != null && entry.key != key)) {
            throw RequestException("Unexpected history identity for $key")
        }
        if (entry == null || entry.changes.isEmpty()) {
            if (newestFirst.isEmpty()) return null
            throw RequestException("Record history ended during pagination for $key")
        }
        if (sortingKey == null) sortingKey = entry.sortingKey
        val changes = entry.changes
        if (upperVersion != null && changes.last().version > upperVersion) {
            throw RequestException("Record history exceeds the requested version for $key")
        }
        val first = changes.first()
        val hasCreation = ObjectCreate in first.changes
        if (hasCreation) {
            if (creationVersion != null && creationVersion != first.version) {
                throw RequestException("Record history spans multiple lifetimes for $key")
            }
            creationVersion = first.version
        }
        for (index in 1 until changes.size) {
            if (changes[index - 1].version >= changes[index].version) {
                throw RequestException("Record history contains duplicate or unordered versions for $key")
            }
            if (ObjectCreate in changes[index].changes) {
                throw RequestException("Record history spans multiple lifetimes for $key")
            }
        }

        // Native stores cap each qualifier independently, so only the newest
        // page of distinct revisions is complete when a sparse field adds older rows.
        val available = changes.size - if (hasCreation) 1 else 0
        val count = minOf(available, pageSize.toInt())
        val overlap = expectedOverlap
        if (overlap != null) {
            val actual = changes.last()
            if (count == 0 || actual.version != overlap.version ||
                !codec.encode(model.Meta.name, DataObjectVersionedChange(key, changes = listOf(overlap)), Int.MAX_VALUE)
                    .contentEquals(codec.encode(model.Meta.name, DataObjectVersionedChange(key, changes = listOf(actual)), Int.MAX_VALUE))
            ) {
                throw RequestException("Record history changed between pages at revision ${overlap.version} for $key")
            }
        }
        val skip = if (overlap == null) 0 else 1
        if ((count - skip).toUInt() >= maxHistoryVersions - newestFirst.size.toUInt()) {
            throw RequestException("Record history exceeds the configured limit of $maxHistoryVersions versions")
        }
        for (index in skip until count) {
            val change = changes[changes.lastIndex - index]
            retain(change)
            newestFirst += change
        }
        if (count < pageSize.toInt()) break

        val oldest = newestFirst.last()
        if (oldest.version == 0uL) break
        if (pageSize > 1u) {
            expectedOverlap = oldest
            upperVersion = oldest.version
            if (maxHistoryBytes != null) {
                val estimated = (remainingBytes / largestRevision).coerceIn(2L, maxPageSize.toLong()).toUInt()
                pageSize = minOf(pageSize * 2u, estimated)
            }
        } else {
            // A single-version backend needs all of its one slot for progress.
            upperVersion = oldest.version - 1uL
        }
    }

    val firstVersion = creationVersion ?: throw RequestException("Record history is missing its creation for $key")
    if (newestFirst.lastOrNull()?.let { it.version <= firstVersion } == true) {
        throw RequestException("Record history contains a change at or before creation for $key")
    }
    val creation = exactCreation?.takeIf {
        it.values.dataModel == model && it.key == key && it.firstVersion == firstVersion && it.lastVersion == firstVersion
    } ?: run {
        val response = execute(model.get(key, toVersion = firstVersion, select = select, filterSoftDeleted = false))
        val snapshot = response.values.singleOrNull()
        if (response.dataModel != model || snapshot == null || snapshot.key != key ||
            snapshot.firstVersion != firstVersion || snapshot.lastVersion != firstVersion
        ) throw RequestException("Creation values do not match the history identity and version for $key")
        snapshot
    }
    val initial = VersionedChanges(firstVersion, buildList {
        add(ObjectCreate)
        addAll(creation.values.toChanges())
        if (creation.isDeleted) add(ObjectSoftDeleteChange(true))
    })
    retain(initial)
    return DataObjectVersionedChange(key, sortingKey, listOf(initial) + newestFirst.asReversed())
}
