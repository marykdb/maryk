package maryk.core.properties.references

import maryk.core.exceptions.UnexpectedValueException
import maryk.core.properties.types.invoke
import maryk.core.protobuf.WriteCache
import maryk.test.ByteCollector
import maryk.test.models.MarykTypeEnum.T1
import maryk.test.models.Measurement
import maryk.test.models.MeasurementType
import maryk.test.models.SimpleMarykTypeEnum.S1
import maryk.test.models.SimpleMarykTypeEnum.S2
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.expect

class SimpleTypedValueReferenceTest {
    private val typedValueReference =
        Measurement.ref { measurement simpleAtType MeasurementType.Number }

    @Test
    fun cacheReferenceTest() {
        assertSame(typedValueReference, Measurement.ref { measurement simpleAtType MeasurementType.Number })
    }

    @Test
    fun indexedBranchesHaveSeparateNamespacesWhileStoredQualifiersStayTheSame() {
        val first = TestMarykModel.ref { multi simpleAtType S1 }
        val second = TestMarykModel.ref { multi simpleAtType S2 }
        assertEquals(first.withLegacyIndexDescriptor().referenceStorageByteArray, second.withLegacyIndexDescriptor().referenceStorageByteArray)
        assertNotEquals(first.referenceStorageByteArray, second.referenceStorageByteArray)
        assertEquals(first.withLegacyIndexDescriptor().toStorageByteArray().toHexString(), first.toStorageByteArray().toHexString())
    }

    @Test
    fun getValueFromMap() {
        val typedValueWrong = T1("string")

        assertFailsWith<UnexpectedValueException> {
            this.typedValueReference.resolveFromAny(typedValueWrong)
        }

        val typedValue = MeasurementType.Number(15.toShort())

        expect(15.toShort()) { this.typedValueReference.resolveFromAny(typedValue) }

        assertFailsWith<UnexpectedValueException> {
            this.typedValueReference.resolveFromAny("wrongInput")
        }
    }

    @Test
    fun testCompleteName() {
        expect("measurement.>Number") { typedValueReference.completeName }
    }

    @Test
    fun writeAndReadStringValue() {
        expect(typedValueReference) { Measurement.getPropertyReferenceByName(typedValueReference.completeName) }
    }

    @Test
    fun writeAndReadTransportBytes() {
        val bc = ByteCollector()
        val cache = WriteCache()

        bc.reserve(
            typedValueReference.calculateTransportByteLength(cache)
        )
        typedValueReference.writeTransportBytes(cache, bc::write)

        expect("020803") { bc.bytes!!.toHexString() }

        expect(typedValueReference) { Measurement.getPropertyReferenceByBytes(bc.size, bc::read) }
    }

    @Test
    fun writeAndReadStorageBytes() {
        val bc = ByteCollector()

        bc.reserve(
            typedValueReference.calculateStorageByteLength()
        )
        typedValueReference.writeStorageBytes(bc::write)

        expect("11") { bc.bytes!!.toHexString() }
    }
}
