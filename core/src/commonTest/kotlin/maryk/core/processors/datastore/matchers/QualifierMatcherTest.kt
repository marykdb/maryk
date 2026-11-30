package maryk.core.processors.datastore.matchers

import maryk.core.processors.datastore.matchers.FuzzyMatchResult.MATCH
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.NO_MATCH
import maryk.core.processors.datastore.matchers.FuzzyMatchResult.OUT_OF_RANGE
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.EmbeddedValuesDefinition
import maryk.core.properties.definitions.list
import maryk.core.properties.references.ListAnyItemReference
import maryk.core.properties.references.ListAnyValuePropertyReference
import maryk.core.query.pairs.with
import maryk.lib.exceptions.ParseException
import maryk.test.models.ComplexModel
import maryk.test.models.TestMarykModel
import maryk.test.models.EmbeddedMarykModel
import kotlin.test.assertIs
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.expect

private object WildcardListModel : RootDataModel<WildcardListModel>() {
    val items by list(1u, valueDefinition = EmbeddedValuesDefinition(dataModel = { EmbeddedMarykModel }))
}

class QualifierMatcherTest {
    @Test
    fun emptyListCanBeProjectedThroughValues() {
        val values = WildcardListModel.create { items with emptyList() }
        val ref = assertIs<ListAnyValuePropertyReference<*>>(WildcardListModel.getPropertyReferenceByName("items.*.value"))
        expect<Any?>(emptyList<String>()) { values[ref] }
    }

    @Test
    fun listProjectionSkipsAbsentOptionalChildren() {
        val values = WildcardListModel.create {
            items with listOf(
                EmbeddedMarykModel.create { value with "absent" },
                EmbeddedMarykModel.create {
                    value with "present"
                    model with EmbeddedMarykModel.create { value with "nested" }
                }
            )
        }
        val ref = assertIs<ListAnyValuePropertyReference<*>>(WildcardListModel.getPropertyReferenceByName("items.*.model.value"))
        expect<Any?>(listOf("nested")) { ref.resolve(values) }
    }

    @Test
    fun listProjectionPreservesCollectionsUntilTheirOwnItemIsSelected() {
        val values = WildcardListModel.create {
            items with listOf(listOf("a", "b"), listOf("c", "d")).map { strings ->
                EmbeddedMarykModel.create {
                    value with "child"
                    marykModel with TestMarykModel.create { listOfString with strings }
                }
            }
        }
        val ref = assertIs<ListAnyValuePropertyReference<*>>(
            WildcardListModel.getPropertyReferenceByName("items.*.marykModel.listOfString.@0")
        )
        expect<Any?>(listOf("a", "c")) { values[ref] }
        expect<Any?>(listOf("a", "c")) { ref.resolve(values) }

        val allItems = assertIs<ListAnyItemReference<*, *>>(
            WildcardListModel.getPropertyReferenceByName("items.*.marykModel.listOfString.*")
        )
        expect<Any?>(listOf("a", "b", "c", "d")) { values[allItems] }
    }

    @Test
    fun listProjectionKeepsItsWildcardWhenMatchingStorage() {
        val ref = WildcardListModel.getPropertyReferenceByName("items.*.value")
        val matcher = assertIs<QualifierFuzzyMatcher>(ref.toQualifierMatcher())
        val row = WildcardListModel.getPropertyReferenceByName("items.@2.value").toStorageByteArray()
        expect(MATCH) { matcher.isMatch(row, 0) }
    }

    @Test
    fun wildcardFindsNamedChildrenOfFixedWidthMapKeys() {
        val matcher = ComplexModel.getPropertyReferenceByName("mapIntObject.*.value").toQualifierMatcher() as QualifierFuzzyMatcher
        for (key in listOf(0u, 9u, UInt.MAX_VALUE)) {
            val row = ComplexModel.getPropertyReferenceByName("mapIntObject.@$key.value").toStorageByteArray()
            expect(MATCH) { matcher.isMatch(row, 0) }
        }
    }

    @Test
    fun wildcardMatchesOnlyTheEntryRowInsideTheRequestedSlice() {
        val matcher = ComplexModel.getPropertyReferenceByName("mapIntObject.*").toQualifierMatcher() as QualifierFuzzyMatcher
        val row = ComplexModel.getPropertyReferenceByName("mapIntObject.@9").toStorageByteArray()
        val child = ComplexModel.getPropertyReferenceByName("mapIntObject.@9.value").toStorageByteArray()
        expect(MATCH) { matcher.isMatch(byteArrayOf(33) + row + byteArrayOf(9), 1, row.size) }
        expect(NO_MATCH) { matcher.isMatch(child, 0) }
        expect(NO_MATCH) { matcher.isMatch(row.copyOf(row.size - 1), 0) }
    }

    @Test
    fun wildcardMapKeysMatchCollectionMarkersAndExcludeTheirChildren() {
        for ((map, childPath) in listOf("mapWithList" to "@0", "mapWithMap" to "@child", "mapWithSet" to "#child")) {
            val matcher = ComplexModel.getPropertyReferenceByName("$map.~").toQualifierMatcher() as QualifierFuzzyMatcher
            val member = ComplexModel.getPropertyReferenceByName("$map.@key").toStorageByteArray()
            val child = ComplexModel.getPropertyReferenceByName("$map.@key.$childPath").toStorageByteArray()
            expect(MATCH) { matcher.isMatch(member, 0) }
            expect(NO_MATCH) { matcher.isMatch(child, 0) }
            expect(NO_MATCH) { matcher.isMatch(member.copyOf(member.size - 1), 0) }
        }
    }

    @Test
    fun exactMatch() {
        val qualifierMatcher = QualifierExactMatcher(
            reference = null,
            ("BBBB").hexToByteArray()
        )
        expect(0) { qualifierMatcher.compareTo("BBBB".hexToByteArray(), 0) }
        expect(0) { qualifierMatcher.compareTo("0000BBBB".hexToByteArray(), 2) }
        expect(17) { qualifierMatcher.compareTo("0000AAAA".hexToByteArray(), 2) }
        expect(-17) { qualifierMatcher.compareTo("0000CCCC".hexToByteArray(), 2) }
    }

    @Test
    fun fuzzyMatch() {
        val qualifierMatcher = QualifierFuzzyMatcher(
            reference = null,
            listOf(
                "bbbb".hexToByteArray(),
                "cccc".hexToByteArray()
            ),
            listOf(
                FuzzyDynamicLengthMatch,
                FuzzyExactLengthMatch(4)
            )
        )
        expect("bbbb") { qualifierMatcher.firstPossible().toHexString() }
        expect(MATCH) { qualifierMatcher.isMatch("00bbbb02ffffccccdddddddd".hexToByteArray(), 1) }
        expect(NO_MATCH) { qualifierMatcher.isMatch("00bbbb02ffffccccdddd".hexToByteArray(), 1) }
        expect(NO_MATCH) { qualifierMatcher.isMatch("00bbbb02ffffaaaadddddddd".hexToByteArray(), 1) }
        expect(OUT_OF_RANGE) { qualifierMatcher.isMatch("00cccc02ffffccccdddddddd".hexToByteArray(), 1) }
    }

    @Test
    fun fuzzyMatchRejectsInvalidRange() {
        val qualifierMatcher = QualifierFuzzyMatcher(
            reference = null,
            listOf("bbbb".hexToByteArray()),
            emptyList()
        )

        expect(NO_MATCH) { qualifierMatcher.isMatch("bbbb".hexToByteArray(), -1, 1) }
        expect(NO_MATCH) { qualifierMatcher.isMatch("bbbb".hexToByteArray(), 0, -1) }
        expect(NO_MATCH) { qualifierMatcher.isMatch("bbbb".hexToByteArray(), 5, 1) }
    }

    @Test
    fun fuzzyMatchHandlesOverflowingLengthAsClampedRange() {
        val qualifierMatcher = QualifierFuzzyMatcher(
            reference = null,
            listOf("bbbb".hexToByteArray()),
            emptyList()
        )

        expect(MATCH) { qualifierMatcher.isMatch("bbbb".hexToByteArray(), 0, Int.MAX_VALUE) }
    }

    @Test
    fun dynamicFuzzyMatchRejectsNegativeLength() {
        val bytes = byteArrayOf(-1, -1, -1, -1, 15)
        var index = 0

        assertFailsWith<ParseException> {
            FuzzyDynamicLengthMatch.skip { bytes[index++] }
        }
    }

    @Test
    fun fuzzyMatchTreatsMalformedDynamicLengthAsNoMatch() {
        val qualifierMatcher = QualifierFuzzyMatcher(
            reference = null,
            listOf("bbbb".hexToByteArray(), "cccc".hexToByteArray()),
            listOf(FuzzyDynamicLengthMatch)
        )

        expect(NO_MATCH) { qualifierMatcher.isMatch("bbbb".hexToByteArray(), 0) }
    }
}
