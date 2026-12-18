package maryk.datastore.shared

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData

/**
 * Read the current projection only if it still matches the live row at the exact
 * [afterVersion] previously read. A missing, deleted or recreated row, or an
 * unavailable revision, never authorizes a write. Use changeIfCurrent on the
 * returned row to guard the gap between comparison and write.
 *
 * Include every property the edit depends on in [select]. A null selection
 * compares the whole row. A reverted edit counts as unchanged by default.
 * [includeIntermediate] also checks each intervening retained revision.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.getIfUnchanged(
    model: DM,
    key: Key<DM>,
    afterVersion: ULong,
    select: RootPropRefGraph<DM>? = null,
    includeIntermediate: Boolean = false,
): ValuesWithMetaData<DM>? {
    val current = getOrNull(model, key, select) ?: return null
    if (current.lastVersion == afterVersion) return current
    if (afterVersion < current.firstVersion || afterVersion > current.lastVersion) return null
    if (!keepAllVersions) throw RequestException("Comparing older revisions requires retained history")

    var upper = if (includeIntermediate) current.lastVersion - 1uL else afterVersion
    while (true) {
        currentCoroutineContext().ensureActive()
        val previous = getOrNull(model, key, select, toVersion = upper) ?: return null
        if (previous.lastVersion > upper) throw RequestException("Historical read exceeded its version bound")
        if (previous.firstVersion != current.firstVersion || previous.lastVersion < afterVersion ||
            previous.values != current.values
        ) return null
        if (previous.lastVersion == afterVersion) return current
        upper = previous.lastVersion - 1uL
    }
}

/** Whether the selected values differ now, including loss of the original live revision. */
suspend fun <DM : IsRootDataModel> IsDataStore.hasDifferences(
    model: DM,
    key: Key<DM>,
    afterVersion: ULong,
    select: RootPropRefGraph<DM>? = null,
): Boolean = getIfUnchanged(model, key, afterVersion, select) == null

/**
 * Whether the selection changed at any retained revision since [afterVersion],
 * including a change later reverted. Stops at the first difference. For net
 * differences use [hasDifferences], which needs at most one historical read.
 */
suspend fun <DM : IsRootDataModel> IsDataStore.hasChanges(
    model: DM,
    key: Key<DM>,
    afterVersion: ULong,
    select: RootPropRefGraph<DM>? = null,
): Boolean = getIfUnchanged(model, key, afterVersion, select, includeIntermediate = true) == null
