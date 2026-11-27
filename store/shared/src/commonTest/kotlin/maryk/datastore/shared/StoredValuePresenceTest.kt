package maryk.datastore.shared

import kotlinx.datetime.LocalTime
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toVarBytes
import maryk.core.properties.definitions.DecimalDefinition
import maryk.core.properties.definitions.GeoPointDefinition
import maryk.core.properties.definitions.MapDefinition
import maryk.core.properties.definitions.NumberDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.TimePrecision
import maryk.core.properties.types.numeric.Float32
import maryk.core.properties.types.numeric.Float64
import maryk.test.distinctFloat32Fixtures
import maryk.test.distinctFloat64Fixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoredValuePresenceTest {
    @Test
    fun canonicalZeroCountAndPropertyDeletionHaveDistinctIdentities() {
        val definition = MapDefinition(keyDefinition = StringDefinition(), valueDefinition = StringDefinition())
        for (count in listOf(0, 1, 127, 128, 16_384)) {
            val bytes = count.toVarBytes()
            assertEquals(count, readStoredCount(bytes))
            assertTrue(hasStoredValuePayload(definition, bytes, 0, bytes.size))
        }
        assertNull(readStoredCount(StoredPropertyDeleteMarker))
        assertFalse(hasStoredValuePayload(definition, StoredPropertyDeleteMarker, 0, 2))
        assertFailsWith<StorageException> { readStoredCount(byteArrayOf(1, 0)) }
        assertFailsWith<StorageException> { readStoredCount(byteArrayOf(0x80.toByte(), 0)) }
        val copy = StoredPropertyDeleteMarker
        copy[0] = 1
        assertTrue(isStoredPropertyDeleteMarker(StoredPropertyDeleteMarker))
    }

    @Test
    fun decimalNoOpUsesFixedScaleAndPreservesDistinctValues() {
        val definition = DecimalDefinition(scale = 2u)
        val stored = Decimal.parse("-12.30")
        assertTrue(areSameStoredScalarValues(definition, stored, Decimal.parse("-12.3")))
        assertTrue(areSameStoredScalarValues(definition, stored, Decimal.parse("-12.300")))
        assertFalse(areSameStoredScalarValues(definition, stored, Decimal.parse("-12.31")))
        assertFalse(areSameStoredScalarValues(definition, stored, Decimal.parse("-12.301")))
    }

    @Test
    fun scalarNoOpUsesStoredTemporalAndCoordinatePrecision() {
        val clock = TimeDefinition(precision = TimePrecision.MILLIS)
        val first = LocalTime(12, 30, 1, 123_000_123)
        val equivalent = LocalTime(12, 30, 1, 123_999_999)
        val next = LocalTime(12, 30, 1, 124_000_000)
        assertTrue(areSameStoredScalarValues(clock, first, equivalent))
        assertFalse(areSameStoredScalarValues(clock, equivalent, next))

        val location = GeoPointDefinition()
        assertTrue(areSameStoredScalarValues(location, GeoPoint(0.0, 0.0), GeoPoint(0.00000001, -0.00000001)))
        assertFalse(areSameStoredScalarValues(location, GeoPoint(0.0, 0.0), GeoPoint(0.0000001, 0.0)))
    }

    @Test
    fun scalarNoOpIdentityUsesTheSchemaFloatingPointWidth() {
        val double = NumberDefinition(type = Float64)
        val float = NumberDefinition(type = Float32)
        assertTrue(areSameStoredScalarValues(double, 1.5, 1.5))
        for ((left, right) in distinctFloat64Fixtures) {
            assertFalse(areSameStoredScalarValues(double, left, right))
            assertTrue(areSameStoredScalarValues(double, left, left))
        }
        for ((left, right) in distinctFloat32Fixtures) {
            assertFalse(areSameStoredScalarValues(float, left, right))
            assertTrue(areSameStoredScalarValues(float, left, left))
        }
        assertTrue(areSameStoredScalarValues(double, Double.NaN, Double.NaN))
        assertTrue(areSameStoredScalarValues(float, Float.NaN, Float.NaN))
    }
}
