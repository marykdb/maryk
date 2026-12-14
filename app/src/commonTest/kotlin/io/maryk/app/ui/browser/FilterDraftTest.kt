package io.maryk.app.ui.browser

import io.maryk.app.data.ScanQueryParser
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.number
import maryk.core.properties.definitions.string
import maryk.core.properties.types.numeric.UInt32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private object Books : RootDataModel<Books>() {
    val year by number(1u, UInt32)
    val title by string(2u)
}

class FilterDraftTest {
    @Test
    fun malformedYamlOperandKeepsTheFilterDraftInvalid() {
        for (operator in listOf(FilterOperator.EQUALS, FilterOperator.VALUE_IN)) {
            val root = FilterGroupState(0)
            root.children.add(FilterConditionState(1, "year", operator, value = "@", values = "@"))
            val draft = root.draft(Books)
            assertNull(draft.yaml)
            assertFalse(draft.canShowRaw)
            assertNotNull(draft.validations[1]?.error)
        }
        assertNull(parseFilterRoot(Books, "@") { 1 })
    }

    @Test
    fun summaryKeepsGroupedAlternativesAndNeverGuessesAtUnparsedYaml() {
        val raw = "!And [!GreaterThan {year: 1970}, !Not [!Or [!Equals {title: Kindred}, !Equals {year: 1999}]]]"
        assertEquals(
            "year > 1970 AND NOT ( title = Kindred OR year = 1999 )",
            buildFilterChips(raw, Books).joinToString(" ") { it.text },
        )
        val unsupported = "!Or [!Equals {year: 2000}, !Unsupported {title: Kindred}]"
        assertEquals("Custom YAML filter", buildFilterChips(unsupported, Books).single().text)
    }

    @Test
    fun numericComparisonsAndNestedGroupsSurviveBuilderRoundTrip() {
        for (raw in listOf(
            "!GreaterThan {year: 1970}",
            "!Range {year: [1970, 1990]}",
            "!And [!GreaterThan {year: 1970}, !Equals {title: 'A, B'}]",
            "!Or [!LessThanEquals {year: 1985}, !Not [!Equals {title: Kindred}]]",
            "!ValueIn {title: ['A, B', Kindred]}",
            "!Exists title",
        )) {
            var id = 0
            val root = assertNotNull(parseFilterRoot(Books, raw) { id++ }, raw)
            val draft = root.draft(Books)
            val yaml = assertNotNull(draft.yaml, "$raw ${draft.validations}")
            assertTrue(draft.canShowRaw)
            assertEquals(ScanQueryParser.parseFilter(Books, raw), ScanQueryParser.parseFilter(Books, yaml), yaml)
        }
    }

    @Test
    fun incompleteConditionsCannotBeDroppedWhenSwitchingToRaw() {
        val root = FilterGroupState(0)
        val condition = FilterConditionState(1)
        root.children.add(condition)
        assertTrue(root.draft(Books).canShowRaw)
        assertNull(root.draft(Books).yaml)
        condition.path = "title"
        assertFalse(root.draft(Books).canShowRaw)
        condition.value = "Kindred"
        assertNotNull(root.draft(Books).yaml)

        val group = FilterGroupState(2, FilterGroupType.OR, negated = true)
        root.children.add(group)
        assertNull(root.draft(Books).yaml)
        assertFalse(root.draft(Books).canShowRaw)
        val year = FilterConditionState(3, "year", FilterOperator.GREATER_THAN, "invalid")
        group.children.add(year)
        group.children.add(FilterConditionState(4, "title", value = "Parable"))
        assertNull(root.draft(Books).yaml)
        assertFalse(root.draft(Books).canShowRaw)
        year.value = "1900"
        assertTrue(root.draft(Books).canShowRaw)
        val yaml = assertNotNull(root.draft(Books).yaml)
        val expected = "!And [!Equals {title: Kindred}, !Not [!Or [!GreaterThan {year: 1900}, !Equals {title: Parable}]]]"
        assertEquals(ScanQueryParser.parseFilter(Books, expected), ScanQueryParser.parseFilter(Books, yaml))
    }
}
