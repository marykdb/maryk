package maryk.core.properties.types

import kotlin.math.atan2
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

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
    val longitudeDelta = (other.longitude - longitude).normalizedLongitudeDegrees().toRadians()
    val latitude1 = latitude.toRadians()
    val latitude2 = other.latitude.toRadians()
    val haversine = sin(latitudeDelta / 2).let { it * it } +
        cos(latitude1) * cos(latitude2) *
        sin(longitudeDelta / 2).let { it * it }
    return MEAN_EARTH_RADIUS_METERS * 2 *
        atan2(sqrt(haversine), sqrt((1.0 - haversine).coerceAtLeast(0.0)))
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
 */
fun GeoPoint.isWithinPolygon(vertices: List<GeoPoint>): Boolean = GeoPolygonGeometry(vertices).contains(this)

/** Latitude and longitude bounds of the continuous edges, including the antimeridian when touched. */
fun List<GeoPoint>.polygonBounds(): GeoBounds = GeoPolygonGeometry(this).bounds

internal class GeoPolygonGeometry(vertices: List<GeoPoint>) {
    private val latitudes = DoubleArray(vertices.size) { vertices[it].latitude }
    private val longitudes = DoubleArray(vertices.size)
    private val signedWest: Double
    private val westTurns: Int
    private val east: Double
    private val closingLongitude: Double
    private val windsAroundWorld: Boolean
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
        closingLongitude = first + 360.0 * closingTurns
        windsAroundWorld = closingTurns != 0
        val allLongitudes = windsAroundWorld || east - longitudes[westIndex] >= 360.0
        val signedEast = vertices[eastIndex].longitude
        // An endpoint on the meridian is stored as either +180 or -180. A
        // wrapped interval reaches both representations in the GeoHash index.
        bounds = GeoBounds(
            south = latitudes.min(),
            west = if (allLongitudes) -180.0 else signedWest.asWestIncludingMeridian(),
            north = latitudes.max(),
            east = if (allLongitudes) 180.0 else signedEast.asEastIncludingMeridian(),
        )
    }

    fun contains(point: GeoPoint): Boolean {
        if (point.latitude !in bounds.south..bounds.north) return false
        if (windsAroundWorld) {
            // Preserve the original nearest lift for rings whose closing edge
            // winds around the world. Their candidate bounds are unrestricted.
            val first = longitudes[0]
            return isOnWindingBoundary(point) ||
                containsUnwrapped(first - first.relativeTo(point.longitude), point.latitude)
        }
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

    private fun isOnWindingBoundary(point: GeoPoint): Boolean {
        for (index in longitudes.indices) {
            val next = (index + 1) % longitudes.size
            val start = longitudes[index]
            val end = if (next == 0) closingLongitude else longitudes[next]
            val west = minOf(start, end)
            val lift = point.longitude + 360.0 * ceil((west - point.longitude) / 360.0)
            if (lift <= maxOf(start, end) && isOnLineSegment(
                    lift, point.latitude, start, latitudes[index], end, latitudes[next],
                )
            ) return true
        }
        return false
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

    val angularDistance = radiusMeters / MEAN_EARTH_RADIUS_METERS
    val latitudeRadians = latitude.toRadians()
    // Convert the distance rather than round-tripping the center through radians.
    val latitudeDelta = angularDistance.toDegrees()
    val south = (latitude - latitudeDelta).coerceAtLeast(-90.0)
    val north = (latitude + latitudeDelta).coerceAtMost(90.0)
    if (south <= -90.0 || north >= 90.0) {
        return GeoBounds(south, -180.0, north, 180.0)
    }

    val longitudeDelta = asin((sin(angularDistance) / cos(latitudeRadians)).coerceIn(-1.0, 1.0)).toDegrees()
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

private fun Double.toRadians() = this * kotlin.math.PI / 180.0
private fun Double.toDegrees() = this * 180.0 / kotlin.math.PI
private fun Double.relativeTo(center: Double): Double = (this - center).normalizedLongitudeDegrees()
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
    val deltaX = endX - startX
    val deltaY = endY - startY
    val cross = (pointX - startX) * deltaY - (pointY - startY) * deltaX
    if (kotlin.math.abs(cross) > 1e-10) return false
    val dot = (pointX - startX) * (pointX - endX) + (pointY - startY) * (pointY - endY)
    return dot <= 1e-10
}
