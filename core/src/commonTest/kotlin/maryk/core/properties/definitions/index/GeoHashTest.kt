package maryk.core.properties.definitions.index

import maryk.checkJsonConversion
import maryk.checkProtoBufConversion
import maryk.checkYamlConversion
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.geoPoint
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.GeoBounds
import maryk.core.properties.types.geoHashBits
import maryk.core.query.DefinitionsConversionContext
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.query.filters.GeoWithinRadius
import maryk.json.JsonReader
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GeoHashTest {
    private object BoundaryKey : RootDataModel<BoundaryKey>(
        keyDefinition = { GeoHash(BoundaryKey.location.ref(), 8u) },
    ) {
        val location by geoPoint(index = 1u, final = true)
    }

    object GeoModel : RootDataModel<GeoModel>(
        indexes = { listOf(GeoHash(GeoModel.location.ref(), 32u)) }
    ) {
        val location by geoPoint(index = 1u, final = true)
    }

    private val context = DefinitionsConversionContext(propertyDefinitions = GeoModel)

    @Test
    fun emitsStableFixedSizePrefix() {
        val point = GeoPoint(52.0907, 5.1214)
        val values = GeoModel.create { location with point }
        val index = GeoModel.Meta.indexes!!.single() as GeoHash

        assertContentEquals(point.geoHashBits(32u), index.toStorageByteArrays(values).single())
        assertEquals(4, index.toStorageByteArrays(values).single().size)
        assertFailsWith<IllegalArgumentException> { GeoHash(GeoModel.location.ref(), 0u) }
    }

    @Test
    fun hashesTheStoredCoordinatesForKeysAndSecondaryIndexes() {
        val supplied = GeoPoint(0.0, -0.00000004)
        val stored = GeoPoint(supplied.latitudeAsInt(), supplied.longitudeAsInt())
        val expected = byteArrayOf(0xc0.toByte())
        assertContentEquals(byteArrayOf(0x6a), supplied.geoHashBits(8u))
        for (point in listOf(supplied, stored)) {
            val index = GeoHash(GeoModel.location.ref(), 8u)
            assertContentEquals(expected, index.toStorageByteArrays(GeoModel.create { location with point }).single())
            assertContentEquals(expected, BoundaryKey.key(BoundaryKey.create { location with point }).bytes)
        }
    }

    @Test
    fun legacyCoordinateEncodingHasASeparateDescriptor() {
        val canonical = GeoHash(GeoModel.location.ref(), 8u)
        val json = checkJsonConversion(canonical, GeoHash.Model, { context })
        val legacyJson = json.replace(Regex(",\\s*\"coordinateFormat\"\\s*:\\s*2"), "")
        val legacy = GeoHash.Model.Serializer.readJson(JsonReader(legacyJson), context).toDataObject()
        assertNotEquals(canonical.referenceStorageByteArray, legacy.referenceStorageByteArray)
        assertNotEquals(canonical, legacy)
        assertEquals(legacy.referenceStorageByteArray, legacy.copy().referenceStorageByteArray)
        val values = GeoModel.create { location with GeoPoint(0.0, -0.00000004) }
        assertContentEquals(byteArrayOf(0x6a), legacy.toStorageByteArrays(values).single())
    }

    @Test
    fun onlyAllowsByteAlignedPrecision() {
        listOf(8u, 48u).forEach { precisionBits ->
            GeoHash(GeoModel.location.ref(), precisionBits)
        }

        listOf(1u, 7u, 9u, 27u, 47u, 49u, 52u).forEach { precisionBits ->
            assertFailsWith<IllegalArgumentException> {
                GeoHash(GeoModel.location.ref(), precisionBits)
            }
        }
    }

    @Test
    fun roundTripsDefinition() {
        val index = GeoHash(GeoModel.location.ref(), 48u)
        checkProtoBufConversion(index, GeoHash.Model, { context })
        checkJsonConversion(index, GeoHash.Model, { context })
        checkYamlConversion(index, GeoHash.Model, { context })
    }

    @Test
    fun rejectsNonByteAlignedPrecisionWhenReadingJsonDefinition() {
        val validJson = checkJsonConversion(
            GeoHash(GeoModel.location.ref(), 8u),
            GeoHash.Model,
            { context },
        )
        val invalidJson = validJson.replace("\"precisionBits\": 8", "\"precisionBits\": 27")
        var characterIndex = 0

        assertFailsWith<IllegalArgumentException> {
            GeoHash.Model.Serializer.readJson(
                JsonReader { invalidJson.getOrNull(characterIndex++) },
                GeoHash.Model.Serializer.transformContext(context),
            ).toDataObject()
        }
    }

    @Test
    fun wrappedBoxVisitingTheSameCellTwiceUsesOnePrefixPerColumn() {
        val index = GeoHash(GeoModel.location.ref(), 8u)
        val prefixes = index.coveringPrefixes(GeoBounds(0.0, 2.0, 0.0, 1.0), maxCells = 16)
        assertEquals(16, prefixes.map { it.single() }.distinct().size)
        assertEquals(16, prefixes.size)
    }

    @Test
    fun boundedCoverageContainsCandidatePoint() {
        val index = GeoHash(GeoModel.location.ref(), 32u)
        val point = GeoPoint(52.0907, 5.1214)
        val prefixes = index.coveringPrefixes(GeoBounds(52.0, 5.0, 52.2, 5.2))

        assertTrue(prefixes.size <= MAX_GEOHASH_COVER_CELLS)
        assertTrue(prefixes.any { prefix ->
            point.geoHashBits(32u).copyOf(prefix.size).contentEquals(prefix)
        })
    }

    @Test
    fun coverUsesTheSameCellAtTheFloatingPointSplit() {
        val index = GeoHash(GeoModel.location.ref(), 48u)
        for (coordinate in listOf(-Double.MIN_VALUE, 0.0, Double.MIN_VALUE)) {
            val point = GeoPoint(coordinate, coordinate)
            val bounds = GeoBounds(coordinate, coordinate, coordinate, coordinate)
            assertContentEquals(point.geoHashBits(48u), index.coveringPrefixes(bounds).single())
        }
    }

    @Test
    fun radiusPlannerMatchesStoredIndexEntry() {
        val point = GeoPoint(52.0907, 5.1214)
        val values = GeoModel.create { location with point }
        val index = GeoHash(GeoModel.location.ref(), 48u)
        val keyRanges = GeoModel.createScanRange(null, null)
        val ranges = index.createScanRange(
            GeoWithinRadius(GeoModel.location.ref(), point, 40_000.0),
            keyRanges,
        )
        val indexValue = index.toStorageByteArrayForIndex(values, ByteArray(16))!!

        assertTrue(ranges.ranges.isNotEmpty())
        assertTrue(
            ranges.matchesPartials(indexValue, length = index.byteSize),
            "Stored geohash must match one planned candidate prefix",
        )
    }
}
