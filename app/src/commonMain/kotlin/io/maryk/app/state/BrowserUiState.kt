package io.maryk.app.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.maryk.app.config.AppPreferences
import io.maryk.app.config.PinnedColumnsRepository
import io.maryk.app.config.sharedPinnedColumns
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.datastore.shared.runCatchingNonFatal

private const val keyCatalogOpen = "ui.catalog.open"
private const val keyInspectorOpen = "ui.inspector.open"
private const val keyGridDensity = "ui.grid.density"
private const val keyColumns = "ui.grid.columns"
private const val keyLastModel = "ui.last.model"
private const val keyResultsTab = "ui.results.tab"

enum class GridDensity {
    COMPACT,
    STANDARD,
    COMFY,
}

enum class ResultsTab(val label: String) {
    DATA("Data"),
    AGGREGATE("Aggregate"),
    MODEL("Model"),
}

@Stable
class BrowserUiState internal constructor(
    private val pinnedColumns: PinnedColumnsRepository,
    private val onPinSaveError: (String) -> Unit = {},
) {
    constructor() : this(sharedPinnedColumns)
    var showCatalog by mutableStateOf(AppPreferences.getBoolean(keyCatalogOpen, true))
        private set

    var showInspector by mutableStateOf(AppPreferences.getBoolean(keyInspectorOpen, false))
        private set

    private data class Panes(val catalog: Boolean, val inspector: Boolean)
    private var widePanes: Panes? = null

    var gridDensity by mutableStateOf(parseDensity(AppPreferences.getString(keyGridDensity, GridDensity.COMPACT.name)))
        private set

    var resultsTab by mutableStateOf(readResultsTab())
        private set

    var lastRefreshLabel by mutableStateOf("Idle")
        private set

    val selectedRowKeys = mutableStateMapOf<Key<IsRootDataModel>, Boolean>()

    val columnVisibility = mutableStateMapOf<String, Set<String>>()

    init {
        readColumns().forEach { (key, value) ->
            columnVisibility[key] = value
        }
    }

    // Narrow windows share one side pane. Switching between models and records
    // there must leave the saved desktop layout intact.
    internal fun setNarrowLayout(narrow: Boolean, inspectingRecord: Boolean) {
        val saved = widePanes
        if (narrow && saved == null) {
            widePanes = Panes(showCatalog, showInspector)
            if (showCatalog && showInspector) {
                showInspector = inspectingRecord
                showCatalog = !inspectingRecord
            }
        } else if (!narrow && saved != null) {
            showCatalog = saved.catalog
            showInspector = saved.inspector
            widePanes = null
        }
    }

    fun toggleCatalog() {
        showCatalog = !showCatalog
        if (widePanes == null) AppPreferences.putBoolean(keyCatalogOpen, showCatalog)
        else if (showCatalog) showInspector = false
    }

    fun toggleInspector() {
        setInspectorOpen(!showInspector)
    }

    fun setInspectorOpen(open: Boolean) {
        showInspector = open
        if (widePanes == null) AppPreferences.putBoolean(keyInspectorOpen, open)
        else if (open) showCatalog = false
    }

    fun markRefreshed(label: String) {
        lastRefreshLabel = label
    }

    fun updateResultsTab(tab: ResultsTab) {
        resultsTab = tab
        AppPreferences.putString(keyResultsTab, tab.name)
    }

    fun updateGridDensity(density: GridDensity) {
        gridDensity = density
        AppPreferences.putString(keyGridDensity, density.name)
    }

    fun lastSelectedModelId(scopeKey: String?): UInt? {
        return readLastModel(scopeKey)
    }

    fun setLastModel(scopeKey: String?, modelId: UInt?) {
        val key = lastModelKey(scopeKey)
        if (modelId != null) {
            AppPreferences.putString(key, modelId.toString())
        } else {
            AppPreferences.putString(key, "")
            AppPreferences.putString(keyLastModel, "")
        }
    }

    fun pinnedPaths(scopeKey: String?, modelId: UInt?): Set<String> {
        if (modelId == null) return emptySet()
        val scopedKey = pinnedKey(scopeKey, modelId)
        return pinnedColumns.columns[scopedKey] ?: pinnedColumns.columns[legacyPinnedKey(modelId)].orEmpty()
    }

    fun isPinned(scopeKey: String?, modelId: UInt?, path: String): Boolean {
        if (modelId == null) return false
        return pinnedPaths(scopeKey, modelId).contains(path)
    }

    fun togglePinned(scopeKey: String?, modelId: UInt?, path: String) {
        if (modelId == null) return
        val key = pinnedKey(scopeKey, modelId)
        val legacyKey = legacyPinnedKey(modelId)
        updatePins { pins ->
            val current = (pins[key] ?: pins.remove(legacyKey)).orEmpty().toMutableSet()
            if (!current.add(path)) current.remove(path)
            pins[key] = current
        }
    }

    fun ensureAutoPins(scopeKey: String?, modelId: UInt?, paths: Set<String>) {
        if (modelId == null) return
        val key = pinnedKey(scopeKey, modelId)
        val legacyKey = legacyPinnedKey(modelId)
        if (!pinnedColumns.needsMigration && (key in pinnedColumns.columns ||
            legacyKey !in pinnedColumns.columns && paths.isEmpty())) return
        updatePins { pins ->
            if (key !in pins) {
                val legacy = pins.remove(legacyKey)
                if (legacy != null || paths.isNotEmpty()) pins[key] = legacy ?: paths
            }
        }
    }

    private fun readColumns(): Map<String, Set<String>> {
        val raw = AppPreferences.getString(keyColumns, "")
        if (raw.isBlank()) return emptyMap()
        return raw.split(";")
            .mapNotNull { entry ->
                val parts = entry.split("=")
                if (parts.size != 2) return@mapNotNull null
                val key = parts[0]
                val values = parts[1].split(",").filter { it.isNotBlank() }.toSet()
                key to values
            }
            .toMap()
    }

    private fun updatePins(change: (MutableMap<String, Set<String>>) -> Unit) {
        runCatchingNonFatal { pinnedColumns.update(change) }.onFailure { failure ->
            onPinSaveError("Could not save column pins. ${failure.message.orEmpty()}".trimEnd())
        }
    }

    private fun pinnedKey(scopeKey: String?, modelId: UInt): String {
        val scope = scopeKey?.takeIf { it.isNotBlank() } ?: "default"
        return "$scope:$modelId"
    }

    private fun legacyPinnedKey(modelId: UInt): String = modelId.toString()

    private fun readLastModel(scopeKey: String?): UInt? {
        val scopedKey = lastModelKey(scopeKey)
        val scoped = AppPreferences.getString(scopedKey, "").toUIntOrNull()
        if (scoped != null) {
            if (AppPreferences.getString(keyLastModel, "").isNotBlank()) {
                AppPreferences.putString(keyLastModel, "")
            }
            return scoped
        }
        val legacy = AppPreferences.getString(keyLastModel, "").toUIntOrNull() ?: return null
        AppPreferences.putString(scopedKey, legacy.toString())
        AppPreferences.putString(keyLastModel, "")
        return legacy
    }

    private fun lastModelKey(scopeKey: String?): String {
        val scope = scopeKey?.takeIf { it.isNotBlank() } ?: "default"
        return "$keyLastModel.$scope"
    }

    private fun readResultsTab(): ResultsTab {
        val raw = AppPreferences.getString(keyResultsTab, ResultsTab.DATA.name)
        return enumValueOrDefault(raw, ResultsTab.DATA)
    }

    private fun parseDensity(value: String): GridDensity {
        return enumValueOrDefault(value, GridDensity.STANDARD)
    }

    private inline fun <reified T : Enum<T>> enumValueOrDefault(value: String, default: T): T =
        try {
            enumValueOf<T>(value)
        } catch (_: IllegalArgumentException) {
            default
        }

}
