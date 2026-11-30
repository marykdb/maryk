package maryk.core.properties.types

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GeoGeometryTest {
    @Test
    fun validatesAndMeasuresPoints() {
        assertFailsWith<IllegalArgumentException> { GeoPoint(Double.NaN, 0.0) }
        assertFailsWith<IllegalArgumentException> { GeoPoint(0.0, Double.POSITIVE_INFINITY) }

        val utrecht = GeoPoint(52.0907, 5.1214)
        val amsterdam = GeoPoint(52.3676, 4.9041)
        assertEquals(34_600.0, utrecht.distanceTo(amsterdam), 500.0)
        assertEquals(0.0, utrecht.distanceTo(utrecht))
    }

    @Test
    fun distanceIsZeroAcrossTheSameMeridianAndAtEitherPole() {
        val east = GeoPoint(15.0, 180.0)
        val west = GeoPoint(15.0, -180.0)
        assertEquals(0.0, east.distanceTo(west))
        assertEquals(0.0, west.distanceTo(east))
        assertEquals(GeoBounds(15.0, 180.0, 15.0, -180.0), east.radiusBounds(0.0))
        assertEquals(GeoBounds(15.0, 180.0, 15.0, -180.0), west.radiusBounds(0.0))
        for (latitude in listOf(-90.0, 90.0)) {
            assertEquals(0.0, GeoPoint(latitude, -35.0).distanceTo(GeoPoint(latitude, 42.0)))
        }
    }

    @Test
    fun matchesInclusiveBoxesIncludingAntimeridian() {
        assertTrue(GeoPoint(10.0, 179.5).isWithinBox(0.0, 170.0, 20.0, -170.0))
        assertTrue(GeoPoint(10.0, -179.5).isWithinBox(0.0, 170.0, 20.0, -170.0))
        assertFalse(GeoPoint(10.0, 0.0).isWithinBox(0.0, 170.0, 20.0, -170.0))
        assertTrue(GeoPoint(20.0, -170.0).isWithinBox(0.0, 170.0, 20.0, -170.0))
        assertFailsWith<IllegalArgumentException> {
            GeoPoint(0.0, 0.0).isWithinBox(10.0, -10.0, 0.0, 10.0)
        }
    }

    @Test
    fun matchesInclusivePolygonsIncludingAntimeridian() {
        val polygon = listOf(
            GeoPoint(0.0, 170.0),
            GeoPoint(0.0, -170.0),
            GeoPoint(20.0, -170.0),
            GeoPoint(20.0, 170.0),
        )

        assertTrue(GeoPoint(10.0, 179.5).isWithinPolygon(polygon))
        assertTrue(GeoPoint(10.0, -179.5).isWithinPolygon(polygon))
        assertTrue(GeoPoint(0.0, 175.0).isWithinPolygon(polygon))
        assertFalse(GeoPoint(10.0, 0.0).isWithinPolygon(polygon))
        assertFailsWith<IllegalArgumentException> {
            GeoPoint(0.0, 0.0).isWithinPolygon(listOf(GeoPoint(0.0, 0.0), GeoPoint(1.0, 1.0)))
        }
    }

    @Test
    fun widePolygonUsesTheContinuousLongitudeOfItsEdges() {
        val ring = listOf(
            GeoPoint(-8.0, -135.0), GeoPoint(-8.0, -5.0), GeoPoint(-8.0, 135.0),
            GeoPoint(8.0, 135.0), GeoPoint(8.0, -5.0), GeoPoint(8.0, -135.0),
        )
        for (vertices in listOf(ring, ring.reversed(), ring.drop(2) + ring.take(2))) {
            assertTrue(GeoPoint(0.0, 70.0).isWithinPolygon(vertices))
            assertTrue(GeoPoint(8.0, 135.0).isWithinPolygon(vertices))
            assertFalse(GeoPoint(0.0, -150.0).isWithinPolygon(vertices))
            assertFalse(GeoPoint(0.0, 150.0).isWithinPolygon(vertices))
            assertEquals(GeoBounds(-8.0, -135.0, 8.0, 135.0), vertices.polygonBounds())
        }
    }

    @Test
    fun windingPolygonIncludesVerticesAndTheShortestClosingEdge() {
        val ring = listOf(GeoPoint(0.0, 0.0), GeoPoint(10.0, 120.0), GeoPoint(0.0, -120.0))
        val edgeMidpoints = listOf(
            GeoPoint(5.0, 60.0), GeoPoint(5.0, 180.0), GeoPoint(5.0, -180.0), GeoPoint(0.0, -60.0),
        )
        for (vertices in listOf(ring, ring.reversed(), ring.drop(1) + ring.take(1))) {
            for (onEdge in ring + edgeMidpoints) {
                assertTrue(onEdge.isWithinPolygon(vertices), "$onEdge on $vertices")
            }
        }
    }

    @Test
    fun createsStableGeohashPrefixes() {
        val point = GeoPoint(52.0907, 5.1214)
        assertContentEquals(point.geoHashBits(32u), point.geoHashBits(32u))
        assertEquals(4, point.geoHashBits(32u).size)
        assertTrue(point.geoHashBits(16u).contentEquals(point.geoHashBits(32u).copyOf(2)))
        assertFailsWith<IllegalArgumentException> { point.geoHashBits(0u) }
        assertFailsWith<IllegalArgumentException> { point.geoHashBits(53u) }
    }
}
