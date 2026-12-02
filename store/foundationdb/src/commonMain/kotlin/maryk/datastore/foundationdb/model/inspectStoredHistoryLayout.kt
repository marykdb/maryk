package maryk.datastore.foundationdb.model

import kotlinx.coroutines.withTimeout
import maryk.core.exceptions.StorageException
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.foundationdb.Database
import maryk.foundationdb.directory.DirectoryLayer
import maryk.foundationdb.directory.asDirectory
import maryk.foundationdb.runSuspend
import kotlin.time.Duration.Companion.seconds

internal data class FoundationDBHistoryLayout(
    val keepAllVersions: Boolean,
    val keepUpdateHistoryIndex: Boolean,
)

/** Read the mode that existing models can currently serve without changing their history state. */
internal suspend fun inspectStoredHistoryLayout(
    db: Database,
    directoryLayer: DirectoryLayer,
    directoryPath: List<String>,
    modelNames: Collection<String>,
): FoundationDBHistoryLayout {
    require(modelNames.isNotEmpty()) { "At least one stored model is required." }
    val root = withTimeout(10.seconds) {
        db.runSuspend { transaction -> directoryLayer.open(transaction, directoryPath).await() }
    }
    var layout: FoundationDBHistoryLayout? = null
    for (batch in modelNames.chunked(32)) {
        val entries = withTimeout(10.seconds) {
            db.runSuspend { transaction ->
                val metadata = batch.associateWith { name -> root.open(transaction, listOf(name, "meta")) }
                val historicTable = batch.associateWith { name ->
                    root.asDirectory().exists(transaction, listOf(name, "table_versioned"))
                }
                batch.map { name ->
                    val prefix = metadata.getValue(name).await().pack()
                    val gap = transaction.get(packKey(prefix, modelHistoryGapKey))
                    val coverage = transaction.get(packKey(prefix, modelUpdateHistoryCoverageKey)).await()
                    val indexEnabled = when {
                        coverage == null -> false
                        coverage.contentEquals(UPDATE_HISTORY_COVERAGE_READY) -> true
                        else -> throw StorageException("Update history for model `$name` is rebuilding. Retry when it is ready.")
                    }
                    FoundationDBHistoryLayout(
                        keepAllVersions = historicTable.getValue(name).await() && gap.await() == null,
                        keepUpdateHistoryIndex = indexEnabled,
                    )
                }
            }
        }
        for (entry in entries) {
            if (layout != null && layout != entry) {
                throw StorageException("FoundationDB models have different history settings. Open a store with a consistent layout.")
            }
            layout = entry
        }
    }
    return checkNotNull(layout)
}
