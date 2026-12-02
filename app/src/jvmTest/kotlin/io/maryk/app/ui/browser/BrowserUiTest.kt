package io.maryk.app.ui.browser

import androidx.compose.ui.unit.dp
import io.maryk.app.state.ModelEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BrowserUiTest {
    @Test
    fun keepsResultsVisibleWithBothSidePanelsOnNarrowWindow() {
        val limits = browserPaneLimits(760.dp, showCatalog = true, showInspector = true)
        assertTrue(limits.catalog > 0.dp && limits.inspector > 0.dp)
        assertEquals(360f, (760.dp - limits.catalog - limits.inspector - 4.dp).value, absoluteTolerance = 0.01f)
    }

    @Test
    fun preservesDefaultSidePanelWidthsOnStandardWindow() {
        val limits = browserPaneLimits(1024.dp, showCatalog = true, showInspector = true)
        assertTrue(limits.catalog >= 280.dp && limits.inspector >= 360.dp)
        assertEquals(0.dp, browserPaneLimits(1024.dp, showCatalog = true, showInspector = false).inspector)
    }

    @Test
    fun shouldRestoreLastModelReturnsFalseWhenModelListIsEmpty() {
        assertFalse(
            shouldRestoreLastModel(
                lastSelectedModelId = 42u,
                models = emptyList(),
            )
        )
    }

    @Test
    fun shouldRestoreLastModelReturnsTrueWhenModelExists() {
        assertTrue(
            shouldRestoreLastModel(
                lastSelectedModelId = 42u,
                models = listOf(ModelEntry(name = "Test", id = 42u)),
            )
        )
    }
}
