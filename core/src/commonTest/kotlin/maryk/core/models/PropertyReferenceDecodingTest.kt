package maryk.core.models

import maryk.core.exceptions.RequestException
import maryk.core.properties.references.AnyPropertyReference
import maryk.core.properties.references.dsl.any
import maryk.core.protobuf.WriteCache
import maryk.lib.exceptions.ParseException
import maryk.test.models.ComplexModel
import maryk.test.models.EmbeddedMarykObject
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PropertyReferenceDecodingTest {
    private fun AnyPropertyReference.encode(): ByteArray {
        val cache = WriteCache()
        calculateTransportByteLength(cache)
        return buildList { writeTransportBytes(cache, ::add) }.toByteArray()
    }

    private fun IsDataModel.fromTransport(bytes: ByteArray): AnyPropertyReference {
        var offset = 0
        return getPropertyReferenceByBytes(bytes.size, { bytes[offset++] })
    }

    private fun IsDataModel.fromStorage(bytes: ByteArray): AnyPropertyReference {
        var offset = 0
        return getPropertyReferenceByStorageBytes(bytes.size, { bytes[offset++] })
    }

    @Test
    fun embeddedObjectChildrenKeepEveryParent() {
        val path = "model.model.value"
        val ref = EmbeddedMarykObject.getPropertyReferenceByName(path)
        assertEquals(path, EmbeddedMarykObject.fromTransport(ref.encode()).completeName)
        assertEquals(path, EmbeddedMarykObject.fromStorage(ref.toStorageByteArray()).completeName)
    }

    @Test
    fun filtersCanFollowObjectReferencesByNameAndTransport() {
        val ref = TestMarykModel.ref { reference { reference { embeddedValues { value } } } }
        assertEquals(ref, TestMarykModel.getPropertyReferenceByName(ref.completeName))
        assertEquals(ref, TestMarykModel.fromTransport(ref.encode()))
        assertFailsWith<RequestException> { ref.toStorageByteArray() }
        val written = mutableListOf<Byte>()
        assertFailsWith<RequestException> { ref.writeStorageBytes(written::add) }
        assertEquals(emptyList(), written)
    }

    @Test
    fun mapWildcardChildrenRoundTripThroughRequestCodecs() {
        val ref = ComplexModel.ref { mapIntObject.any { model { value } } }
        assertEquals(ref, ComplexModel.getPropertyReferenceByName(ref.completeName))
        assertEquals(ref, ComplexModel.fromTransport(ref.encode()))
    }

    @Test
    fun namedQualifiersValidateEveryStoredType() {
        for ((model, path) in listOf(
            EmbeddedMarykObject to "model.model.value",
            TestMarykModel to "embeddedValues.model.value",
        )) {
            val valid = model.getPropertyReferenceByName(path).toStorageByteArray()
            assertEquals(path, model.fromStorage(valid).completeName)
            for (offset in valid.indices) {
                val invalid = valid.copyOf()
                invalid[offset] = ((invalid[offset].toInt() and 0xf8) or 2).toByte()
                assertFailsWith<ParseException>("$path at $offset") { model.fromStorage(invalid) }
            }
        }
    }

    @Test
    fun collectionWildcardsRequireTheirWireTypeAtEveryDepth() {
        for ((model, path) in listOf(
            TestMarykModel to "list.*", TestMarykModel to "setOfString.*", TestMarykModel to "map.*",
            ComplexModel to "mapWithList.@a.*", ComplexModel to "mapWithSet.@b.*", ComplexModel to "mapWithMap.@b.~",
        )) {
            val bytes = model.getPropertyReferenceByName(path).encode()
            assertEquals(path, model.fromTransport(bytes).completeName)
            bytes[bytes.lastIndex] = (bytes.last().toInt() or 5).toByte()
            assertFailsWith<ParseException>(path) { model.fromTransport(bytes) }
        }
    }

    @Test
    fun mapLookupUsesTheKeyDefinitionsWireType() {
        val bytes = ComplexModel.getPropertyReferenceByName("mapIntObject.@2").encode()
        assertEquals("mapIntObject.@2", ComplexModel.fromTransport(bytes).completeName)
        bytes[1] = 5
        assertFailsWith<ParseException> { ComplexModel.fromTransport(bytes) }
    }
}
