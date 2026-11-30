package maryk.datastore.shared.updates

import maryk.core.models.IsRootDataModel
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.types.Key
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.ScanType.IndexScan
import maryk.datastore.shared.ScanType.TableScan
import maryk.datastore.shared.orderToScanType
import maryk.datastore.shared.planTableScan
import maryk.datastore.shared.primaryStartInEqualityIndex

/** Classify how the serving query establishes its initial scan boundary. */
enum class OrderedScanStart {
    Stable,
    KeyDerivedIndex,
    RecordDerivedIndex,
    Unknown;

    fun canResume(supportsGapFrame: Boolean): Boolean = when (this) {
        Stable -> true
        KeyDerivedIndex -> supportsGapFrame
        RecordDerivedIndex, Unknown -> false
    }
}

/** A connection's opening header does not carry the index entry resolved from the supplied start key. */
fun ScanUpdatesRequest<*>.orderedScanStart(): OrderedScanStart {
    val key = startKey ?: return OrderedScanStart.Stable
    val keyRanges = dataModel.createScanRange(where, key.bytes, includeStart)
    if (keyRanges.ranges.isEmpty()) return OrderedScanStart.Stable
    val indexScan = when (val scan = dataModel.orderToScanType(order, keyRanges.equalPairs)) {
        is IndexScan -> scan
        is TableScan -> {
            if (keyRanges.isSingleKey() || filterSoftDeleted && !keyRanges.uniques.isNullOrEmpty()) return OrderedScanStart.Stable
            planTableScan(scan, keyRanges, allowTableScan = true) as? IndexScan ?: return OrderedScanStart.Stable
        }
        else -> return OrderedScanStart.Stable
    }
    val indexRanges = indexScan.index.createScanRange(where, keyRanges)
    return when {
        indexRanges.ranges.isEmpty() -> OrderedScanStart.Stable
        primaryStartInEqualityIndex(indexScan, indexRanges) != null -> OrderedScanStart.KeyDerivedIndex
        else -> OrderedScanStart.RecordDerivedIndex
    }
}

enum class OrderedOpeningMode {
    Point,
    Scan,
}

/** The next state is adopted after the adapter delivers every event in this step. */
data class OrderedOpeningStep<DM : IsRootDataModel>(
    val state: OrderedReconnect<DM>,
    val events: List<IsUpdateResponse<DM>>,
)

/** Reduce a decoded point opening or scan retry without transport effects. */
class OrderedReconnect<DM : IsRootDataModel> private constructor(
    private val checkpoint: QueryCheckpoint,
    private val awaitingPointReset: Boolean,
    private val keys: List<Key<DM>>?,
    private val nextIndex: Int,
) {
    constructor(checkpoint: QueryCheckpoint, mode: OrderedOpeningMode) :
        this(checkpoint, mode == OrderedOpeningMode.Point, null, 0)

    val complete: Boolean get() = !awaitingPointReset && keys?.size == nextIndex

    fun accept(update: IsUpdateResponse<DM>): OrderedOpeningStep<DM> {
        val openingKeys = keys
        if (openingKeys == null) {
            check(update is OrderedKeysUpdate) { "Remote rebuild is missing its ordered opening" }
            val nextCheckpoint = checkpoint.advanceTo(QueryCheckpoint(update.version))
            val next = OrderedReconnect(nextCheckpoint, awaitingPointReset, update.keys.toList(), 0)
            val header = update.copy(version = nextCheckpoint.value)
            val events = if (awaitingPointReset) listOf(header)
            else listOf(header, InitialValuesUpdate<DM>(nextCheckpoint.value, emptyList()))
            return OrderedOpeningStep(next, events)
        }

        if (awaitingPointReset) {
            // Recorded deletions precede a point reset and keep their source revisions.
            if (update is RemovalUpdate) return OrderedOpeningStep(this, listOf(update))
            if (update is InitialValuesUpdate) {
                val index = if (update.values.isEmpty()) 0 else openingKeys.size
                val reset = update.copy(version = checkpoint.advanceTo(QueryCheckpoint(update.version)).value)
                return OrderedOpeningStep(OrderedReconnect(checkpoint, false, openingKeys, index), listOf(reset))
            }
            // Older peers send point changes directly without a reset.
            return OrderedOpeningStep(OrderedReconnect(checkpoint, false, openingKeys, openingKeys.size), listOf(update))
        }

        check(update is AdditionUpdate && update.insertionIndex == nextIndex && update.key == openingKeys.getOrNull(nextIndex)) {
            "Remote rebuild did not return its next ordered snapshot row"
        }
        val row = if (update.version < checkpoint.value) {
            val revision = RecordRevision(update.recordVersion ?: update.version)
            update.copy(version = checkpoint.value, recordVersion = revision.value)
        } else update
        return OrderedOpeningStep(OrderedReconnect(checkpoint, false, openingKeys, nextIndex + 1), listOf(row))
    }
}
