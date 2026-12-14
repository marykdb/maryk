package io.maryk.app.state

import io.maryk.app.config.AppPreferences
import io.maryk.app.config.PinnedColumnsRepository
import io.maryk.app.config.withStoreConfigLock
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull

class BrowserUiStateTest {
    @Test
    fun rowHeightIsRestoredWhenReopeningTheBrowser() {
        val state = BrowserUiState()
        val original = state.gridDensity
        try {
            for (density in GridDensity.entries) {
                state.updateGridDensity(density)
                assertEquals(density, state.gridDensity)
                assertEquals(density, BrowserUiState().gridDensity)
            }
        } finally {
            state.updateGridDensity(original)
        }
    }

    @Test
    fun narrowWindowsShareOneSidePaneWithoutOverwritingDesktopPreferences() {
        val state = BrowserUiState()
        val catalog = state.showCatalog
        val inspector = state.showInspector
        state.setNarrowLayout(narrow = true, inspectingRecord = false)
        state.setInspectorOpen(true)
        assertTrue(state.showInspector)
        assertFalse(state.showCatalog)
        state.toggleCatalog()
        assertTrue(state.showCatalog)
        assertFalse(state.showInspector)
        state.setNarrowLayout(narrow = true, inspectingRecord = true)
        assertTrue(state.showCatalog)
        state.toggleInspector()
        assertFalse(state.showCatalog)
        assertTrue(state.showInspector)
        val anotherWindow = BrowserUiState()
        assertEquals(catalog, anotherWindow.showCatalog)
        assertEquals(inspector, anotherWindow.showInspector)
        state.setNarrowLayout(narrow = false, inspectingRecord = true)
        assertEquals(catalog, state.showCatalog)
        assertEquals(inspector, state.showInspector)
    }

    @Test
    fun setLastModelNullClearsPersistedSelectionForScope() {
        val scope = "scope-a"
        val original = BrowserUiState().lastSelectedModelId(scope)
        try {
            val state = BrowserUiState()
            state.setLastModel(scope, 123u)
            assertEquals(123u, BrowserUiState().lastSelectedModelId(scope))

            state.setLastModel(scope, null)
            assertNull(BrowserUiState().lastSelectedModelId(scope))
        } finally {
            BrowserUiState().setLastModel(scope, original)
        }
    }

    @Test
    fun lastModelSelectionIsScopedPerConnection() {
        val state = BrowserUiState()
        val scopeA = "scope-a"
        val scopeB = "scope-b"
        val originalA = state.lastSelectedModelId(scopeA)
        val originalB = state.lastSelectedModelId(scopeB)
        try {
            state.setLastModel(scopeA, 11u)
            state.setLastModel(scopeB, 22u)

            assertEquals(11u, BrowserUiState().lastSelectedModelId(scopeA))
            assertEquals(22u, BrowserUiState().lastSelectedModelId(scopeB))
        } finally {
            state.setLastModel(scopeA, originalA)
            state.setLastModel(scopeB, originalB)
        }
    }

    @Test
    fun legacyLastModelSelectionMigratesOnceAndClearsGlobalFallback() {
        val scopeA = "legacy-scope-a"
        val scopeB = "legacy-scope-b"
        val scopedKeyA = "ui.last.model.$scopeA"
        val scopedKeyB = "ui.last.model.$scopeB"
        val legacyKey = "ui.last.model"
        val originalScopedA = AppPreferences.getString(scopedKeyA, "")
        val originalScopedB = AppPreferences.getString(scopedKeyB, "")
        val originalLegacy = AppPreferences.getString(legacyKey, "")
        try {
            AppPreferences.putString(scopedKeyA, "")
            AppPreferences.putString(scopedKeyB, "")
            AppPreferences.putString(legacyKey, "44")

            assertEquals(44u, BrowserUiState().lastSelectedModelId(scopeA))
            assertNull(BrowserUiState().lastSelectedModelId(scopeB))
            assertEquals("", AppPreferences.getString(legacyKey, ""))
        } finally {
            AppPreferences.putString(scopedKeyA, originalScopedA)
            AppPreferences.putString(scopedKeyB, originalScopedB)
            AppPreferences.putString(legacyKey, originalLegacy)
        }
    }

    @Test
    fun pinnedPathsAreScopedAcrossOpenWindowsAndRestarts() = withPins { file ->
        val repository = PinnedColumnsRepository(file.toString()) { "" }
        val firstWindow = BrowserUiState(repository)
        val secondWindow = BrowserUiState(repository)
        firstWindow.togglePinned("first", 7u, "alpha")
        assertEquals(setOf("alpha"), secondWindow.pinnedPaths("first", 7u))
        assertFalse(secondWindow.isPinned("second", 7u, "alpha"))
        val restarted = BrowserUiState(PinnedColumnsRepository(file.toString()) { "" })
        assertEquals(setOf("alpha"), restarted.pinnedPaths("first", 7u))
    }

    @Test
    fun ambiguousLegacyPinsCannotBeReplacedByAPartialMigration() = withPins { file ->
        for (legacy in listOf("9=first;9=second", "9=first;broken", "9=first;10=second=third")) {
            val repository = PinnedColumnsRepository(file.toString()) { legacy }
            assertFailsWith<IllegalArgumentException> { repository.update { it["10"] = setOf("new") } }
            assertTrue(Files.notExists(file))
        }
    }

    @Test
    fun existingScopedAndLegacyPinsMigrateAndLookupDoesNotWrite() = withPins { file ->
        val legacy = "9=legacy-pin;new:9=scoped-pin;empty:9="
        val state = BrowserUiState(PinnedColumnsRepository(file.toString()) { legacy })
        assertEquals(setOf("legacy-pin"), state.pinnedPaths("first", 9u))
        assertTrue(Files.notExists(file))

        state.ensureAutoPins("new", 9u, setOf("auto-pin"))
        state.togglePinned("new", 9u, "manual-pin")
        assertEquals(setOf("legacy-pin"), state.pinnedPaths("first", 9u))
        state.ensureAutoPins("first", 9u, setOf("auto-pin"))
        val reopened = BrowserUiState(PinnedColumnsRepository(file.toString()) { legacy })
        assertEquals(setOf("legacy-pin"), reopened.pinnedPaths("first", 9u))
        assertEquals(setOf("scoped-pin", "manual-pin"), reopened.pinnedPaths("new", 9u))
        assertEquals(emptySet(), reopened.pinnedPaths("second", 9u))
        reopened.ensureAutoPins("empty", 9u, setOf("auto-pin"))
        assertEquals(emptySet(), reopened.pinnedPaths("empty", 9u))
    }

    @Test
    fun automaticAndManualPinsSurviveAboveThePreferencesLimit() = withPins { file ->
        val errors = mutableListOf<String>()
        val state = BrowserUiState(PinnedColumnsRepository(file.toString()) { "" }, errors::add)
        val automatic = setOf("shipment.delivery.trackingNumber", "warehouse.allocationZone", "billing.reconciliation.reference")
        val manual = "nested.map/key,with;punctuation=value"
        for (index in 1..96) {
            state.ensureAutoPins("store-$index", 1u, automatic)
            state.togglePinned("store-$index", 1u, manual)
        }
        assertTrue(Files.size(file) > 8192)
        assertTrue(errors.isEmpty(), errors.joinToString())
        val reopened = BrowserUiState(PinnedColumnsRepository(file.toString()) { "" })
        for (index in 1..96) assertEquals(automatic + manual, reopened.pinnedPaths("store-$index", 1u))
        assertEquals(emptySet(), reopened.pinnedPaths("other", 1u))
    }

    @Test
    fun failedWritesKeepAcceptedPinsAndIndependentWritersMerge() = withPins { file ->
        val errors = mutableListOf<String>()
        val first = BrowserUiState(PinnedColumnsRepository(file.toString()) { "" }, errors::add)
        val second = BrowserUiState(PinnedColumnsRepository(file.toString()) { "" })
        first.togglePinned("first", 1u, "saved")
        val saved = Files.readString(file)
        withStoreConfigLock(file.toString()) {
            first.togglePinned("first", 1u, "blocked")
        }
        assertEquals(saved, Files.readString(file))
        assertEquals(setOf("saved"), first.pinnedPaths("first", 1u))
        assertTrue(errors.single().contains("Another instance"))

        Files.writeString(file, "{\"interrupted\":")
        first.togglePinned("first", 1u, "blocked")
        assertEquals("{\"interrupted\":", Files.readString(file))
        assertEquals(setOf("saved"), first.pinnedPaths("first", 1u))
        assertEquals(2, errors.size)

        Files.writeString(file, saved)
        second.togglePinned("second", 1u, "other")
        first.togglePinned("first", 1u, "after retry")
        val reopened = BrowserUiState(PinnedColumnsRepository(file.toString()) { "" })
        assertEquals(setOf("saved", "after retry"), reopened.pinnedPaths("first", 1u))
        assertEquals(setOf("other"), reopened.pinnedPaths("second", 1u))

        Files.delete(file)
        first.togglePinned("first", 1u, "discarded")
        assertTrue(Files.notExists(file))
        assertEquals(setOf("saved", "after retry"), first.pinnedPaths("first", 1u))
        assertTrue(errors.last().contains("file is missing"))
    }

    private fun withPins(test: (Path) -> Unit) {
        val directory = Files.createTempDirectory("maryk-column-pins-")
        try { test(directory.resolve("pins.json")) }
        finally { directory.toFile().deleteRecursively() }
    }
}
