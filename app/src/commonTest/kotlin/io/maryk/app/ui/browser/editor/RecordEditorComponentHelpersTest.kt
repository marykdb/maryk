package io.maryk.app.ui.browser.editor

import io.maryk.app.ui.browser.ReferenceLookup
import io.maryk.app.ui.browser.buildReferencePreviewYaml
import io.maryk.app.ui.browser.tooltipText
import maryk.core.properties.definitions.ListDefinition
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.SetDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.types.numeric.UInt32
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordEditorComponentHelpersTest {
    @Test
    fun referenceSearchIncludesTheNameAndSortValuesOutsideTheShortPreview() {
        val candidate = ReferenceCandidate(
            keyText = "AAAAAg",
            title = "The Left Hand of Darkness",
            summary = "author: Ursula K. Le Guin",
            sortValues = listOf("1969", "Science fiction"),
        )
        assertTrue(candidate.matches("AAAAAg"))
        assertTrue(candidate.matches("left hand"))
        assertTrue(candidate.matches("LE GUIN"))
        assertTrue(candidate.matches("1969"))
        assertTrue(candidate.matches("fiction"))
        assertFalse(candidate.matches("Kindred"))
    }

    @Test
    fun loadReferencePickerPagesIncludesCandidatesBeyondFirstPage() = runBlocking {
        val rows = mutableListOf<Int>()
        loadReferencePickerPages<String, Int>(onPage = { rows.addAll(it) }) { cursor ->
            when (cursor) {
                null -> ReferencePickerPage((1..50).toList(), "second")
                "second" -> {
                    assertEquals((1..50).toList(), rows)
                    ReferencePickerPage(listOf(51), null)
                }
                else -> error("Unexpected cursor: $cursor")
            }
        }

        assertEquals((1..51).toList(), rows)
    }

    @Test
    fun loadReferencePickerPagesRejectsACursorThatDoesNotAdvance() = runBlocking<Unit> {
        assertFailsWith<IllegalStateException> {
            loadReferencePickerPages<String, Int>(onPage = {}) {
                ReferencePickerPage(listOf(1), "unchanged")
            }
        }
    }

    @Test
    fun shouldUseMultilineTextEditorForLargeStrings() {
        val large = StringDefinition(maxSize = 500u)
        val small = StringDefinition(maxSize = 499u)
        val number = NumberDefinition(type = UInt32)

        assertTrue(shouldUseMultilineTextEditor("Description", large))
        assertFalse(shouldUseMultilineTextEditor("Description", small))
        assertFalse(shouldUseMultilineTextEditor("Description", number))
    }

    @Test
    fun shouldUseMultilineTextEditorSkipsKeyLabels() {
        val large = StringDefinition(maxSize = 500u)

        assertFalse(shouldUseMultilineTextEditor("Key 1", large))
        assertFalse(shouldUseMultilineTextEditor("key something", large))
    }

    @Test
    fun buildEditorHeaderLabelRendersRequiredAndCount() {
        assertEquals("Items * (3)", buildEditorHeaderLabel("Items", required = true, countLabel = "3"))
        assertEquals("Items", buildEditorHeaderLabel("Items", required = false, countLabel = null))
        assertEquals("Items *", buildEditorHeaderLabel("Items", required = true, countLabel = ""))
    }

    @Test
    fun mapContentStartIndentComputesExpectedOffsets() {
        assertEquals(140, mapContentStartIndent(indent = 0, isIncMap = true))
        assertEquals(148, mapContentStartIndent(indent = 0, isIncMap = false))
        assertEquals(176, mapContentStartIndent(indent = 3, isIncMap = true))
        assertEquals(184, mapContentStartIndent(indent = 3, isIncMap = false))
    }

    @Test
    fun referenceTooltipDistinguishesReadFailureFromAbsentRecord() {
        assertEquals("No reference.", ReferenceLookup(error = "No reference.").tooltipText())
        assertEquals("Loading…", ReferenceLookup(loading = true).tooltipText())
        assertEquals("Not found.", ReferenceLookup().tooltipText())
        assertEquals("Could not load reference: Offline", ReferenceLookup(error = "Could not load reference: Offline").tooltipText())
    }

    @Test
    fun buildReferencePreviewYamlTruncatesLineOverflow() {
        val yaml = (1..12).joinToString(separator = "\n") { "line$it" }
        assertEquals((1..10).joinToString(separator = "\n") { "line$it" } + "\n…", buildReferencePreviewYaml(yaml, maxLines = 10))
        assertEquals("line1\nline2", buildReferencePreviewYaml("line1\nline2", maxLines = 10))
    }

    @Test
    fun isUnsetLikeMultiTypeValueTreatsEmptyCollectionsAndTextAsUnset() {
        val stringDefinition = StringDefinition(minSize = 1u)
        val listDefinition = ListDefinition(
            required = false,
            valueDefinition = StringDefinition(),
        )
        val setDefinition = SetDefinition(
            required = false,
            valueDefinition = StringDefinition(),
        )
        val mapDefinition = MapDefinition(
            required = false,
            keyDefinition = StringDefinition(),
            valueDefinition = StringDefinition(),
        )

        assertTrue(isUnsetLikeMultiTypeValue(stringDefinition, ""))
        assertTrue(isUnsetLikeMultiTypeValue(listDefinition, emptyList<String>()))
        assertTrue(isUnsetLikeMultiTypeValue(setDefinition, emptySet<String>()))
        assertTrue(isUnsetLikeMultiTypeValue(mapDefinition, emptyMap<String, String>()))
        assertFalse(isUnsetLikeMultiTypeValue(stringDefinition, "set"))
    }

    @Test
    fun canChangeMultiTypeSelectionAllowsTypeFinalWhenValueUnset() {
        val definition = StringDefinition()

        assertTrue(
            canChangeMultiTypeSelection(
                enabled = true,
                typeIsFinal = true,
                currentSubDefinition = definition,
                currentValue = "",
            ),
        )
        assertFalse(
            canChangeMultiTypeSelection(
                enabled = true,
                typeIsFinal = true,
                currentSubDefinition = definition,
                currentValue = "set",
            ),
        )
        assertTrue(
            canChangeMultiTypeSelection(
                enabled = true,
                typeIsFinal = false,
                currentSubDefinition = definition,
                currentValue = "set",
            ),
        )
        assertFalse(
            canChangeMultiTypeSelection(
                enabled = false,
                typeIsFinal = false,
                currentSubDefinition = definition,
                currentValue = "",
            ),
        )
    }
}
