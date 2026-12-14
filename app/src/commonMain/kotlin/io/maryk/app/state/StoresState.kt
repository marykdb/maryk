package io.maryk.app.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.maryk.app.config.StoreConfigConflict
import io.maryk.app.config.StoreConfigLoad
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import io.maryk.app.config.StoreRepository
import maryk.datastore.shared.runCatchingNonFatal

@Stable
class StoresState(
    private val repository: StoreRepository,
) {
    var stores by mutableStateOf<List<StoreDefinition>>(emptyList())
        private set

    var loadError by mutableStateOf<String?>(null)
        private set

    var showStoreEditor by mutableStateOf(false)
        private set

    var editingStore by mutableStateOf<StoreDefinition?>(null)
        private set

    internal var initialStoreKind by mutableStateOf(StoreKind.ROCKS_DB)
        private set

    var pendingRemovalStore by mutableStateOf<StoreDefinition?>(null)
        private set

    internal var confirmWindowClose: ((proceed: () -> Unit) -> Boolean)? = null

    internal fun requestWindowClose(onClosed: () -> Unit) {
        val close = {
            closeStoreEditor()
            cancelStoreRemoval()
            onClosed()
        }
        if (confirmWindowClose?.invoke(close) != true) close()
    }

    fun loadStores() {
        runCatchingNonFatal { repository.loadForBrowser() }
            .onSuccess(::applyConfiguration)
            .onFailure { error ->
                loadError = "Could not load saved stores. ${error.message ?: error::class.simpleName}"
            }
    }

    fun openStoreEditor(store: StoreDefinition? = null) {
        editingStore = store
        initialStoreKind = store?.type ?: StoreKind.ROCKS_DB
        showStoreEditor = true
    }

    internal fun addStore(kind: StoreKind) {
        openStoreEditor()
        initialStoreKind = kind
    }

    // The failed window may refer to a connection that has since been
    // reloaded or removed. Never replace a draft open in the Stores window.
    internal fun editableStore(id: String): StoreDefinition? {
        if (showStoreEditor || pendingRemovalStore != null || loadError != null) return null
        return stores.firstOrNull { it.id == id }
    }

    fun closeStoreEditor() {
        editingStore = null
        showStoreEditor = false
    }

    fun upsertStore(definition: StoreDefinition) {
        val expected = if (showStoreEditor) editingStore else stores.firstOrNull { it.id == definition.id }
        saveStore(expected, definition)
    }

    fun requestStoreRemoval(definition: StoreDefinition) {
        pendingRemovalStore = definition
    }

    fun cancelStoreRemoval() {
        pendingRemovalStore = null
    }

    fun confirmStoreRemoval() {
        val definition = pendingRemovalStore ?: return
        saveStore(definition, null)
        pendingRemovalStore = null
    }

    private fun saveStore(expected: StoreDefinition?, replacement: StoreDefinition?) {
        check(loadError == null) { "Reload saved stores before changing them." }
        try {
            stores = repository.updateStore(expected, replacement)
        } catch (conflict: StoreConfigConflict) {
            applyConfiguration(conflict.current)
            throw conflict
        }
    }

    private fun applyConfiguration(config: StoreConfigLoad) {
        stores = config.stores.sortedBy { it.name.lowercase() }
        loadError = config.problemLines.takeIf { it.isNotEmpty() }?.let { lines ->
            val displayed = lines.take(5).joinToString()
            val more = if (lines.size > 5) " and ${lines.size - 5} more" else ""
            "Invalid, duplicate, or unsupported store entries on lines $displayed$more. Fix the saved configuration, then retry."
        }
    }
}
