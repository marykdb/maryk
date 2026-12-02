package io.maryk.app.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.maryk.app.state.BrowserState
import io.maryk.app.state.RecordDetails
import io.maryk.app.state.loadRecordDetails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maryk.core.models.IsRootDataModel
import maryk.core.models.key
import maryk.datastore.shared.runCatchingNonFatal

internal data class ReferenceLookup(
    val details: RecordDetails? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

@Composable
internal fun rememberReferenceLookup(state: BrowserState, model: IsRootDataModel?, keyText: String): ReferenceLookup {
    if (keyText.isBlank()) return ReferenceLookup(error = "No reference.")
    state.timeTravelInputError?.let { return ReferenceLookup(error = it) }
    val connection = state.activeConnection ?: return ReferenceLookup(error = "No connection.")
    if (model == null) return ReferenceLookup(error = "Referenced model is unavailable.")
    val key = remember(model, keyText) { runCatchingNonFatal { model.key(keyText.trim()) }.getOrNull() }
        ?: return ReferenceLookup(error = "Invalid key.")
    val toVersion = state.currentTimeTravelVersion()
    var lookup by remember(connection, model, key, toVersion) { mutableStateOf(ReferenceLookup(loading = true)) }
    LaunchedEffect(connection, model, key, toVersion) {
        val result = withContext(Dispatchers.IO) {
            runCatchingNonFatal { loadRecordDetails(connection.dataStore, model, key, toVersion) }
        }
        lookup = result.fold(
            onSuccess = { ReferenceLookup(details = it) },
            onFailure = { ReferenceLookup(error = "Could not load reference: ${it.message ?: it::class.simpleName}") },
        )
    }
    return lookup
}

internal fun ReferenceLookup.tooltipText(): String = when {
    loading -> "Loading…"
    error != null -> error
    details == null -> "Not found."
    else -> buildReferencePreviewYaml(details.yaml)
}

internal fun buildReferencePreviewYaml(yaml: String, maxLines: Int = 10): String {
    val lines = yaml.lineSequence().take(maxLines + 1).toList()
    if (lines.size <= maxLines) return yaml
    return lines.take(maxLines).joinToString(separator = "\n") + "\n…"
}
