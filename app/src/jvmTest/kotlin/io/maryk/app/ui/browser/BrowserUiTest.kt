package io.maryk.app.ui.browser

import androidx.compose.ui.unit.dp
import io.maryk.app.state.ModelEntry
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.Check
import maryk.core.query.changes.ObjectCreate
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.VersionedChanges
import maryk.core.query.pairs.with
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private object PreviewBook : RootDataModel<PreviewBook>() {
    val title by string(1u)
    val author by string(2u)
    val genres by list(3u, valueDefinition = StringDefinition())
}

class BrowserUiTest {
    @Test
    fun comparisonUsesOnlyThePreviousKnownScalarValueFromTheSameRecord() {
        val title = PreviewBook.ref { title }
        val author = PreviewBook.ref { author }
        val history = listOf(
            VersionedChanges(1uL, listOf(ObjectCreate, Change(title with "Draft"))),
            VersionedChanges(2uL, listOf(Check(title with "Draft"), Change(author with "Writer"))),
            VersionedChanges(3uL, listOf(Change(title with "Final"))),
            VersionedChanges(4uL, listOf(Change(title with null))),
            VersionedChanges(5uL, listOf(Change(title with "New"))),
            VersionedChanges(6uL, listOf(ObjectCreate, Change(title with "Other book"))),
        )
        val previous = previousScalarValues(history)
        assertEquals(setOf(3uL), previous.keys)
        val change = buildChangeEntries(history[2].changes, previous.getValue(3uL)).single()
        assertEquals("\"Draft\"", change.previous)
        assertEquals("\"Final\"", change.detail)
    }

    @Test
    fun historyDistinguishesStoredEditsFromCreationAndChecks() {
        val title = PreviewBook.ref { title }
        val initial = buildChangeEntries(listOf(ObjectCreate, Change(title with "Draft")))
        val edit = buildChangeEntries(listOf(Check(title with "Draft"), Change(title with "Final")))

        assertEquals(listOf(ChangeAction.CREATED, ChangeAction.ADDED), initial.map { it.action })
        assertEquals(listOf(ChangeAction.CHECKED, ChangeAction.CHANGED), edit.map { it.action })
        assertEquals(ChangeAction.DELETED, buildChangeEntries(listOf(ObjectSoftDeleteChange(true))).single().action)
        assertEquals(ChangeAction.RESTORED, buildChangeEntries(listOf(ObjectSoftDeleteChange(false))).single().action)
    }

    @Test
    fun previewOmitsDisplayedFieldsAndSummarizesCollections() {
        val book = PreviewBook.create {
            title with "Kindred"
            author with "Octavia E. Butler"
            genres with listOf("Fiction", "Fantasy")
        }
        assertEquals(
            "author: \"Octavia E. Butler\" · genres: 2 items",
            otherFieldPreview(book, setOf("title")),
        )
        assertEquals("—", otherFieldPreview(book, setOf("title", "author", "genres")))
    }

    @Test
    fun previewKeepsAnEscapedStringOnOneLineAndStopsBeforeASplitSurrogatePair() {
        val title = "a".repeat(159) + "📚"
        val book = PreviewBook.create {
            PreviewBook.title with title
            author with "First\nLast"
            genres with emptyList()
        }
        assertEquals("title: \"" + "a".repeat(159) + "\"…", otherFieldPreview(book, setOf("author", "genres")))
        assertEquals("author: \"First\\nLast\"", otherFieldPreview(book, setOf("title", "genres")))
    }

    @Test
    fun gridCountDistinguishesLoadedRowsFromTheSelectionAndFinalTotal() {
        assertEquals("0 records", gridCountLabel(0, hasMore = false, selected = 0))
        assertEquals("1 record", gridCountLabel(1, hasMore = false, selected = 1))
        assertEquals("1+ records", gridCountLabel(1, hasMore = true, selected = 0))
        assertEquals("3 selected · 50+ records", gridCountLabel(50, hasMore = true, selected = 3))
    }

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
