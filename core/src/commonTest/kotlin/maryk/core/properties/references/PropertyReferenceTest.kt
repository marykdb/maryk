package maryk.core.properties.references

import kotlinx.datetime.LocalTime
import maryk.core.exceptions.RequestException
import maryk.core.exceptions.UnexpectedValueException
import maryk.core.models.RootDataModel
import maryk.core.processors.datastore.matchers.FuzzyExactLengthMatch
import maryk.core.processors.datastore.matchers.QualifierExactMatcher
import maryk.core.processors.datastore.matchers.QualifierFuzzyMatcher
import maryk.core.processors.datastore.matchers.ReferencedQualifierMatcher
import maryk.core.properties.IsPropertyContext
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.embed
import maryk.core.properties.definitions.string
import maryk.core.properties.definitions.wrapper.FlexBytesDefinitionWrapper
import maryk.core.properties.references.Model.test
import maryk.core.properties.references.dsl.any
import maryk.core.protobuf.WriteCache
import maryk.lib.exceptions.ParseException
import maryk.test.ByteCollector
import maryk.test.models.ComplexModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.expect

private object Model : RootDataModel<Model>() {
    val test by string(1u)
    val embeddedObject by embed(
        index = 2u,
        dataModel = { this@Model }
    )
}

private val ref = test.ref()
private val subRef = test.ref(Model.embeddedObject.ref())

internal class PropertyReferenceTest {
    @Test
    fun queryAndPendingReferencesRejectStorageBeforeWritingAParentPrefix() {
        val references = listOf<AnyPropertyReference>(
            TestMarykModel.ref { listOfString.any() },
            TestMarykModel.ref { map.anyKey() },
            TestMarykModel.ref { map.anyValue() },
            TestMarykModel.ref { setOfString.any() },
            TestMarykModel.ref { map.key(LocalTime(0, 0)) },
            TestMarykModel.incMap.addIndexRef(0, TestMarykModel.incMap.ref()),
            TestMarykModel.ref { embeddedValues { marykModel { map.anyValue() } } },
        )
        for (reference in references) {
            var written = 0
            val failure = assertFailsWith<RequestException> { reference.writeStorageBytes { written++ } }
            assertTrue(reference.completeName in failure.message.orEmpty())
            assertFailsWith<RequestException> { reference.writeSelfStorageBytes { written++ } }
            assertFailsWith<RequestException> { reference.toStorageByteArray() }
            assertEquals(0, written, reference.completeName)
        }
    }

    @Test
    fun legacyReferenceMemberBackslashesRemainLiteral() {
        assertEquals("a\\b", "a\\b".unescapeReferenceSegment())
        assertEquals("a\\", "a\\".unescapeReferenceSegment())
        assertEquals("\\0", "\\0".unescapeReferenceSegment())
        assertFailsWith<IllegalArgumentException> { "".escapeReferenceSegment() }
    }

    @Test
    fun cacheTest() {
        assertSame(ref, test.ref())
        assertSame(subRef, test.ref(Model.embeddedObject.ref()))
    }

    @Test
    fun getValueFromList() {
        val values = Model.create {
            test with "±testValue"
        }

        expect("±testValue") { ref.resolveFromAny(values) }

        assertFailsWith<UnexpectedValueException> {
            ref.resolveFromAny(123)
        }
    }

    @Test
    fun unwrap() {
        val list = subRef.unwrap()

        expect("embeddedObject") { list[0].completeName }
        expect(subRef) { list[1] as ValueWithFlexBytesPropertyReference<*, *, *, *> }
    }

    @Test
    fun getCompleteName() {
        expect("test") { ref.completeName }
        expect("embeddedObject.test") { subRef.completeName }
    }

    @Test
    fun testHashCode() {
        expect("test".hashCode()) { ref.hashCode() }
    }

    @Test
    fun testCompareTo() {
        expect(test.ref()) { ref }
        assertNotEquals<IsPropertyReference<*, *, *>>(
            Model.embeddedObject.ref(), ref
        )
    }

    @Test
    fun writeAndReadTransportBytes() {
        val bc = ByteCollector()
        val cache = WriteCache()

        bc.reserve(
            subRef.calculateTransportByteLength(cache)
        )
        subRef.writeTransportBytes(cache, bc::write)

        expect("0201") { bc.bytes!!.toHexString() }

        expect(subRef) { Model.getPropertyReferenceByBytes(bc.size, bc::read) }
    }

    @Test
    fun writeAndReadStorageBytes() {
        val bc = ByteCollector()

        bc.reserve(
            subRef.calculateStorageByteLength()
        )
        subRef.writeStorageBytes(bc::write)

        expect("1609") { bc.bytes!!.toHexString() }

        expect(subRef) { Model.getPropertyReferenceByStorageBytes(bc.size, bc::read) }
    }

    @Test
    fun toStorageByteArrayWithPrefixRejectsInvalidRangeBeforeAllocation() {
        assertFailsWith<IndexOutOfBoundsException> {
            ref.toStorageByteArray(byteArrayOf(1), offset = 0, length = Int.MAX_VALUE)
        }

        assertFailsWith<IndexOutOfBoundsException> {
            ref.toStorageByteArray(byteArrayOf(1), offset = -1, length = 1)
        }
    }

    @Test
    fun rejectsTruncatedPropertyReferenceBytes() {
        val transportBytes = byteArrayOf(0x82.toByte())
        var transportIndex = 0
        assertFailsWith<ParseException> {
            Model.getPropertyReferenceByBytes(1, { transportBytes[transportIndex++] })
        }

        val storageBytes = byteArrayOf(0x96.toByte())
        var storageIndex = 0
        assertFailsWith<ParseException> {
            Model.getPropertyReferenceByStorageBytes(1, { storageBytes[storageIndex++] })
        }
    }

    @Test
    fun rejectsTruncatedIncMapStorageReferenceBytes() {
        val storageBytes = "940104".hexToByteArray()
        var storageIndex = 0

        assertFailsWith<ParseException> {
            TestMarykModel.getPropertyReferenceByStorageBytes(storageBytes.size, { storageBytes[storageIndex++] })
        }
    }

    @Test
    fun compatibleWithModel() {
        assertTrue {
            ref.isCompatibleWithModel(Model)
        }

        assertTrue {
            subRef.isCompatibleWithModel(Model)
        }

        // Property definition wrapper which does not exist on Model
        val invalid = FlexBytesDefinitionWrapper<String, String, IsPropertyContext, StringDefinition, Any>(
            3u,
            "invalid",
            StringDefinition()
        )

        val invalidRef = invalid.ref()
        assertFalse {
            invalidRef.isCompatibleWithModel(Model)
        }

        val invalidSubRef = invalid.ref(Model.embeddedObject.ref())
        assertFalse {
            invalidSubRef.isCompatibleWithModel(Model)
        }
    }

    @Test
    fun createMatcher() {
        val matcher = subRef.toQualifierMatcher()

        assertIs<QualifierExactMatcher>(matcher).apply {
            expect("1609") { qualifier.toHexString() }
        }
    }

    @Test
    fun createReferenceMatcher() {
        val matcher = TestMarykModel.ref { reference { string } }.toQualifierMatcher()

        assertIs<QualifierExactMatcher>(matcher).apply {
            expect("71") { qualifier.toHexString() }
            assertIs<ReferencedQualifierMatcher>(referencedQualifierMatcher).apply {
                expect(TestMarykModel.ref { reference }) { reference }
                assertIs<QualifierExactMatcher>(qualifierMatcher).apply {
                    expect("09") { qualifier.toHexString() }
                }
            }
        }
    }

    @Test
    fun createFuzzyReferenceMatcher() {
        val matcher = ComplexModel.ref { incMap.any { marykModel { reference { map.anyValue() } } } }.toQualifierMatcher()

        assertIs<QualifierFuzzyMatcher>(matcher).apply {
            expect("44") { firstPossible().toHexString() }
            expect(2) { qualifierParts.size }
            expect("1e71") { qualifierParts[1].toHexString() }
            expect(1) { fuzzyMatchers.size }

            fuzzyMatchers.first().let { matcher ->
                assertIs<FuzzyExactLengthMatch>(matcher).apply {
                    expect(4) { length }
                }
            }

            assertIs<ReferencedQualifierMatcher>(referencedQualifierMatcher).apply {
                expect(ComplexModel.ref { incMap.any { marykModel { reference } } }) { reference }

                assertIs<QualifierFuzzyMatcher>(qualifierMatcher).apply {
                    expect("54") { firstPossible().toHexString() }
                    expect(1) { qualifierParts.size }
                    expect(1) { fuzzyMatchers.size }

                    fuzzyMatchers.first().let { matcher ->
                        assertIs<FuzzyExactLengthMatch>(matcher).apply {
                            expect(3) { length }
                        }
                    }
                }
            }
        }
    }
}
