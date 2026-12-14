package maryk.core.properties.types

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.ulp

const val MEAN_EARTH_RADIUS_METERS = 6_371_008.8

data class GeoBounds(
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
)

/** Great-circle distance using the Haversine formula and mean Earth radius. */
fun GeoPoint.distanceTo(other: GeoPoint): Double {
    if (latitude == other.latitude && (longitude == other.longitude || latitude == 90.0 || latitude == -90.0)) return 0.0

    val latitudeDelta = (other.latitude - latitude).toRadians()
    if (abs(latitude) == 90.0 || abs(other.latitude) == 90.0) return MEAN_EARTH_RADIUS_METERS * abs(latitudeDelta)
    val longitudeDelta = (other.longitude - longitude).normalizedLongitudeDegrees()
    val cosines = cos(latitude.toRadians()) * cos(other.latitude.toRadians())
    val haversine = sin(latitudeDelta / 2).squared() + cosines * sin(longitudeDelta.toRadians() / 2).squared()
    // Near the antipode, subtracting from one loses the last centimetres.
    // The complement is itself the haversine to the opposite point.
    val complement = if (haversine <= 0.5) 1.0 - haversine else {
        sin((latitude + other.latitude).toRadians() / 2).squared() +
            cosines * sin((180.0 - abs(longitudeDelta)).toRadians() / 2).squared()
    }
    return MEAN_EARTH_RADIUS_METERS * 2 * atan2(sqrt(haversine), sqrt(complement))
}

/** Inclusive geographic box. A west bound above east denotes antimeridian crossing. */
fun GeoPoint.isWithinBox(south: Double, west: Double, north: Double, east: Double): Boolean {
    require(south.isFinite() && north.isFinite()) { "Latitude bounds must be finite" }
    require(west.isFinite() && east.isFinite()) { "Longitude bounds must be finite" }
    require(south in -90.0..90.0 && north in -90.0..90.0) { "Latitude bounds must be within -90..90" }
    require(west in -180.0..180.0 && east in -180.0..180.0) { "Longitude bounds must be within -180..180" }
    require(south <= north) { "South bound must not exceed north bound" }

    val longitudeMatches = if (west <= east) {
        longitude in west..east
    } else {
        longitude >= west || longitude <= east
    }
    return latitude in south..north && longitudeMatches
}

/**
 * Inclusive point-in-polygon test. Polygon edges follow the shortest longitude path,
 * so polygons may cross the antimeridian without repeating or shifting vertices.
 * Odd winding includes the pole nearer the latitude range midpoint (north on ties).
 */
fun GeoPoint.isWithinPolygon(vertices: List<GeoPoint>): Boolean = GeoPolygonGeometry(vertices).contains(this)

/** Bounds of the edges and interior, including any enclosed polar cap. */
fun List<GeoPoint>.polygonBounds(): GeoBounds = GeoPolygonGeometry(this).bounds

internal class GeoPolygonGeometry(vertices: List<GeoPoint>) {
    private val latitudes = DoubleArray(vertices.size) { vertices[it].latitude }
    private val longitudes = DoubleArray(vertices.size)
    private val signedWest: Double
    private val westTurns: Int
    private val east: Double
    private val windsAroundWorld: Boolean
    private val includesSouthPole: Boolean
    val bounds: GeoBounds

    init {
        require(vertices.size >= 3) { "A polygon needs at least three vertices" }
        val first = vertices.first().longitude
        longitudes[0] = first
        var westIndex = 0
        var westernTurns = 0
        var eastIndex = 0
        var turns = 0
        var previous = first
        for (index in 1..vertices.lastIndex) {
            val current = vertices[index].longitude
            turns += longitudeStep(previous, current)
            val unwrapped = current + 360.0 * turns
            longitudes[index] = unwrapped
            if (unwrapped < longitudes[westIndex]) {
                westIndex = index
                westernTurns = turns
            }
            if (unwrapped > longitudes[eastIndex]) eastIndex = index
            previous = current
        }
        signedWest = vertices[westIndex].longitude
        westTurns = westernTurns
        east = longitudes[eastIndex]
        val closingTurns = turns + longitudeStep(previous, first)
        windsAroundWorld = closingTurns != 0
        val south = latitudes.min()
        val north = latitudes.max()
        val separatesPoles = closingTurns % 2 != 0
        includesSouthPole = separatesPoles && south + north < 0.0
        // Use the original signed endpoints for every winding edge so rotating
        // the ring cannot change rounding through a different longitude lift.
        if (windsAroundWorld) for (i in vertices.indices) longitudes[i] = vertices[i].longitude
        val allLongitudes = windsAroundWorld || east - longitudes[westIndex] >= 360.0
        val signedEast = vertices[eastIndex].longitude
        // An endpoint on the meridian is stored as either +180 or -180. A
        // wrapped interval reaches both representations in the GeoHash index.
        bounds = GeoBounds(
            south = if (includesSouthPole) -90.0 else south,
            west = if (allLongitudes) -180.0 else signedWest.asWestIncludingMeridian(),
            north = if (separatesPoles && !includesSouthPole) 90.0 else north,
            east = if (allLongitudes) 180.0 else signedEast.asEastIncludingMeridian(),
        )
    }

    fun contains(point: GeoPoint): Boolean {
        if (point.latitude !in bounds.south..bounds.north) return false
        if (windsAroundWorld) return containsWinding(point)
        // Test the copies of the point at the same longitudes as the unwrapped ring.
        val offset = when {
            signedWest == -180.0 && point.longitude == 180.0 -> -1
            point.longitude < signedWest -> 1
            else -> 0
        }
        var longitude = point.longitude + 360.0 * (westTurns + offset)
        while (longitude <= east) {
            if (containsUnwrapped(longitude, point.latitude)) return true
            longitude += 360.0
        }
        return false
    }

    private fun containsWinding(point: GeoPoint): Boolean {
        // Walk up the point's meridian from the south pole. Count each edge
        // on [west, east) so a shared vertex toggles parity only on a crossing.
        var inside = includesSouthPole
        for (index in longitudes.indices) {
            val next = (index + 1) % longitudes.size
            val low = if (longitudes[index] <= longitudes[next]) index else next
            val high = if (low == index) next else index
            val wraps = longitudes[high] - longitudes[low] > 180.0
            val west = if (wraps) high else low
            val east = if (wraps) low else high
            val x1 = longitudes[west]
            val x2 = longitudes[east] + if (wraps) 360.0 else 0.0
            val signed = if (point.longitude == 180.0) -180.0 else point.longitude
            val x = if (signed < x1) signed + 360.0 else signed
            if (x > x2) continue
            val y1 = latitudes[west]
            val y2 = latitudes[east]
            if (isOnLineSegment(x, point.latitude, x1, y1, x2, y2)) return true
            if (x < x2 && y1 + (x - x1) * (y2 - y1) / (x2 - x1) < point.latitude) inside = !inside
        }
        return inside
    }

    private fun containsUnwrapped(longitude: Double, latitude: Double): Boolean {
        var inside = false
        var previous = longitudes.lastIndex
        for (current in longitudes.indices) {
            val firstX = longitudes[previous]
            val firstY = latitudes[previous]
            val secondX = longitudes[current]
            val secondY = latitudes[current]
            if (isOnLineSegment(longitude, latitude, firstX, firstY, secondX, secondY)) return true
            if ((firstY > latitude) != (secondY > latitude)) {
                val crossing = (secondX - firstX) * (latitude - firstY) / (secondY - firstY) + firstX
                if (crossing > longitude) inside = !inside
            }
            previous = current
        }
        return inside
    }
}

private fun longitudeStep(previous: Double, current: Double): Int = when {
    current - previous < -180.0 -> 1
    current - previous > 180.0 -> -1
    else -> 0
}

/** Conservative spherical bounding box for an inclusive radius query. */
fun GeoPoint.radiusBounds(radiusMeters: Double): GeoBounds {
    require(radiusMeters.isFinite() && radiusMeters >= 0.0) {
        "Radius must be a finite, non-negative number of metres"
    }
    if (radiusMeters >= PI * MEAN_EARTH_RADIUS_METERS) {
        return GeoBounds(-90.0, -180.0, 90.0, 180.0)
    }

    // Round the candidate envelope outwards before the trigonometric
    // conversions. A tiny inward error at a cell split can lose an entire
    // geohash prefix. The final distance check uses the unmodified radius.
    val guard = if (radiusMeters == 0.0) 0.0 else 16 * PI.ulp
    val angularDistance = radiusMeters / MEAN_EARTH_RADIUS_METERS + guard
    val latitudeRadians = latitude.toRadians()
    // Convert the distance rather than round-tripping the center through radians.
    val latitudeDelta = angularDistance.toDegrees()
    val south = (latitude - latitudeDelta).coerceAtLeast(-90.0)
    val north = (latitude + latitudeDelta).coerceAtMost(90.0)
    if (south <= -90.0 || north >= 90.0) {
        return GeoBounds(south, -180.0, north, 180.0)
    }

    val longitudeDelta = asin((sin(angularDistance) / cos(latitudeRadians) + guard).coerceAtMost(1.0)).toDegrees()
    return GeoBounds(
        south = south,
        west = (longitude - longitudeDelta).normalizedLongitudeDegrees().asWestIncludingMeridian(),
        north = north,
        east = (longitude + longitudeDelta).normalizedLongitudeDegrees().asEastIncludingMeridian(),
    )
}

/**
 * Stable geohash prefix with longitude and latitude bits interleaved.
 * Unused low bits of the final byte are zero.
 */
fun GeoPoint.geoHashBits(precisionBits: UInt = 32u): ByteArray {
    require(precisionBits in 1u..52u) { "Geohash precision must be within 1..52 bits" }

    var south = -90.0
    var north = 90.0
    var west = -180.0
    var east = 180.0
    val result = ByteArray((precisionBits.toInt() + 7) / 8)

    repeat(precisionBits.toInt()) { bitIndex ->
        val high = if (bitIndex % 2 == 0) {
            val middle = (west + east) / 2
            if (longitude >= middle) {
                west = middle
                true
            } else {
                east = middle
                false
            }
        } else {
            val middle = (south + north) / 2
            if (latitude >= middle) {
                south = middle
                true
            } else {
                north = middle
                false
            }
        }
        if (high) {
            val byteIndex = bitIndex / 8
            result[byteIndex] = (result[byteIndex].toInt() or (1 shl (7 - bitIndex % 8))).toByte()
        }
    }
    return result
}

private fun Double.squared() = this * this
private fun Double.toRadians() = this * PI / 180.0
private fun Double.toDegrees() = this * 180.0 / PI
private fun Double.asWestIncludingMeridian() = if (this == -180.0) 180.0 else this
private fun Double.asEastIncludingMeridian() = if (this == 180.0) -180.0 else this
private fun Double.normalizedLongitudeDegrees(): Double {
    var normalized = this
    while (normalized < -180.0) normalized += 360.0
    while (normalized > 180.0) normalized -= 360.0
    return normalized
}
private fun isOnLineSegment(
    pointX: Double,
    pointY: Double,
    startX: Double,
    startY: Double,
    endX: Double,
    endY: Double,
): Boolean {
    if (pointX < minOf(startX, endX) || pointX > maxOf(startX, endX) ||
        pointY < minOf(startY, endY) || pointY > maxOf(startY, endY)
    ) return false
    val deltaX = endX - startX
    val deltaY = endY - startY
    val cross = (pointX - startX) * deltaY - (pointY - startY) * deltaX
    // The cross product scales with the edge length. Allow rounding of the
    // coordinates and products without imposing a fixed area on small rings.
    val tolerance = 8 * (maxOf(startX.ulp, endX.ulp) * abs(deltaY) + maxOf(startY.ulp, endY.ulp) * abs(deltaX))
    return abs(cross) <= tolerance
}
