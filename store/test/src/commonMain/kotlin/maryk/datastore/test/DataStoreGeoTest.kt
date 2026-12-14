package maryk.datastore.test

import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.geoPoint
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.string
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.Key
import maryk.core.properties.types.distanceTo
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GeoWithinBox
import maryk.core.query.filters.GeoWithinPolygon
import maryk.core.query.filters.GeoWithinRadius
import maryk.core.query.filters.IsFilter
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.AbstractDataStore
import maryk.datastore.shared.ScanRangeLimitExceeded
import maryk.datastore.shared.scanPageWithinBudget
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

object GeoLocation : RootDataModel<GeoLocation>(
    indexes = { listOf(GeoHash(GeoLocation.location.ref(), 32u)) },
) {
    val name by string(index = 1u)
    val location by geoPoint(index = 2u)
}

suspend fun assertGeoRadiusCandidateCoverage(store: IsDataStore) {
    val split = GeoPoint(-86.8359375, 0.0)
    val crossing = GeoPoint(10.0, 179.9999)
    val polar = GeoPoint(89.999, 179.8)
    val equator = GeoPoint(0.0, 0.0)
    val west = GeoPoint(0.0, -1.7470402)
    val points = listOf(
        split, GeoPoint(split.latitude - 0.0000001, 0.0),
        crossing, GeoPoint(10.0, -179.9999), GeoPoint(10.0, 179.9),
        polar, GeoPoint(90.0, 0.0), GeoPoint(89.999, 0.0), GeoPoint(89.0, 0.0),
        GeoPoint(0.0, 180.0), GeoPoint(0.0, -180.0), GeoPoint(90.0, -135.0),
        GeoPoint(-90.0, 35.0), GeoPoint(-90.0, -42.0),
        equator, GeoPoint(0.0, 0.0000001),
    )
    val rowKeys = store.execute(GeoLocation.add(*points.mapIndexed { index, point ->
        GeoLocation.create {
            name with index.toString()
            location with point
        }
    }.toTypedArray())).statuses.map { assertIs<AddSuccess<GeoLocation>>(it).key }
    val primary = store.execute(GeoLocation.get(*rowKeys.toTypedArray())).values
    assertEquals(points.size, primary.size)
    for ((center, radius) in listOf(
        split to 0.0, crossing to 100.0, polar to 1_000.0, west to west.distanceTo(equator),
    )) {
        val reference = primary.filter { row -> center.distanceTo(row.values { location }!!) <= radius }.map { it.key }.toSet()
        val response = store.execute(GeoLocation.scan(where = GeoWithinRadius(GeoLocation.location.ref(), center, radius)))
        assertIs<FetchByIndexScan>(response.dataFetchType)
        assertEquals(reference, response.values.map { it.key }.toSet(), "radius $radius at $center")
    }
    for ((center, matches) in listOf(
        points[9] to listOf(9, 10), points[10] to listOf(9, 10),
        points[11] to listOf(6, 11), points[12] to listOf(12, 13),
    )) {
        val expected = matches.map { rowKeys[it] }.toSet()
        val filter = GeoWithinRadius(GeoLocation.location.ref(), center, 0.0)
        val indexed = store.execute(GeoLocation.scan(where = filter))
        assertIs<FetchByIndexScan>(indexed.dataFetchType)
        assertEquals(expected, indexed.values.map { it.key }.toSet(), "indexed radius zero at $center")
        val direct = store.execute(GeoLocation.get(*rowKeys.toTypedArray(), where = filter))
        assertEquals(expected, direct.values.map { it.key }.toSet(), "direct radius zero at $center")
    }
}

suspend fun assertGeoPolygonCandidateCoverage(store: IsDataStore) {
    val samples = listOf(
        GeoPoint(0.0, -135.0), GeoPoint(0.0, 0.0), GeoPoint(0.0, 70.0), GeoPoint(8.0, 135.0),
        GeoPoint(0.0, -150.0), GeoPoint(0.0, 150.0),
        GeoPoint(15.0, 175.0), GeoPoint(15.0, 180.0), GeoPoint(15.0, -180.0), GeoPoint(15.0, -179.9),
        GeoPoint(31.000001, 12.000001), GeoPoint(31.0000011, 12.000001),
    )
    val keys = store.execute(GeoLocation.add(*samples.mapIndexed { index, point ->
        GeoLocation.create { name with "sample-$index"; location with point }
    }.toTypedArray())).statuses.map { assertIs<AddSuccess<GeoLocation>>(it).key }

    val wide = listOf(
        GeoPoint(-8.0, -135.0), GeoPoint(-8.0, -5.0), GeoPoint(-8.0, 135.0),
        GeoPoint(8.0, 135.0), GeoPoint(8.0, -5.0), GeoPoint(8.0, -135.0),
    )
    if (store is AbstractDataStore) {
        val noMatches = GeoLocation.scan(where = Equals(GeoLocation.name.ref() with "absent"), limit = 1u, allowTableScan = true)
        assertFailsWith<ScanRangeLimitExceeded> { store.scanPageWithinBudget(noMatches, 2) }
        assertEquals(0, store.scanPageWithinBudget(noMatches, 12).values.size)
        val indexed = GeoLocation.scan(where = GeoWithinPolygon(GeoLocation.location.ref(), wide))
        assertFailsWith<ScanRangeLimitExceeded> { store.scanPageWithinBudget(indexed, 1) }
    }
    val meridianEdge = listOf(
        GeoPoint(11.0, 170.0), GeoPoint(11.0, 180.0),
        GeoPoint(19.0, 180.0), GeoPoint(19.0, 170.0),
    )
    for ((vertices, expected) in listOf(
        wide to keys.slice(0..3).toSet(),
        wide.reversed() to keys.slice(0..3).toSet(),
        meridianEdge to keys.slice(6..8).toSet(),
        listOf(GeoPoint(20.0, 0.0), GeoPoint(20.0, 120.0), GeoPoint(20.0, -120.0)) to keys.slice(10..11).toSet(),
        listOf(GeoPoint(31.0, 12.0), GeoPoint(31.0, 12.000002), GeoPoint(31.000002, 12.0)) to setOf(keys[10]),
    )) {
        val filter = GeoWithinPolygon(GeoLocation.location.ref(), vertices)
        val direct = store.execute(GeoLocation.get(*keys.toTypedArray(), where = filter))
        assertEquals(expected, direct.values.map { it.key }.toSet(), "direct polygon $vertices")
        val indexed = store.execute(GeoLocation.scan(where = filter))
        assertIs<FetchByIndexScan>(indexed.dataFetchType)
        assertEquals(expected, indexed.values.map { it.key }.toSet(), "indexed polygon $vertices")
    }
}

class DataStoreGeoTest(
    private val dataStore: IsDataStore,
) : IsDataStoreTest {
    private val keys = mutableListOf<Key<GeoLocation>>()

    override val allTests = mapOf(
        "executesGeoRadiusIndexScan" to ::executesGeoRadiusIndexScan,
        "executesGeoBoxIndexScanAcrossAntimeridian" to ::executesGeoBoxIndexScanAcrossAntimeridian,
        "executesGeoPolygonIndexScanAcrossAntimeridian" to ::executesGeoPolygonIndexScanAcrossAntimeridian,
        "combinesGeoFiltersOnOneIndex" to ::combinesGeoFiltersOnOneIndex,
        "combinesGeoIndexWithOrdinaryFilter" to ::combinesGeoIndexWithOrdinaryFilter,
    )

    override suspend fun initData() {
        listOf(
            "Utrecht" to GeoPoint(52.0907, 5.1214),
            "Amsterdam" to GeoPoint(52.3676, 4.9041),
            "Dateline east" to GeoPoint(10.0, 179.5),
            "Dateline west" to GeoPoint(10.0, -179.5),
            "New York" to GeoPoint(40.7128, -74.0060),
        ).forEach { (name, location) ->
            val status = dataStore.execute(
                GeoLocation.add(GeoLocation.create {
                    this.name with name
                    this.location with location
                }),
            ).statuses.single()
            keys += assertStatusIs<AddSuccess<GeoLocation>>(status).key
        }
    }

    override suspend fun resetData() {
        dataStore.execute(GeoLocation.delete(*keys.toTypedArray(), hardDelete = true)).statuses.forEach { status ->
            assertStatusIs<DeleteSuccess<GeoLocation>>(status)
        }
        keys.clear()
    }

    private suspend fun executesGeoRadiusIndexScan() {
        assertMatches(
            GeoWithinRadius(GeoLocation.location.ref(), GeoPoint(52.0907, 5.1214), 40_000.0),
            "Utrecht",
            "Amsterdam",
        )
    }

    private suspend fun executesGeoBoxIndexScanAcrossAntimeridian() {
        assertMatches(
            GeoWithinBox(GeoLocation.location.ref(), 0.0, 170.0, 20.0, -170.0),
            "Dateline east",
            "Dateline west",
        )
    }

    private suspend fun executesGeoPolygonIndexScanAcrossAntimeridian() {
        assertMatches(
            GeoWithinPolygon(
                GeoLocation.location.ref(),
                GeoPoint(0.0, 170.0),
                GeoPoint(0.0, -170.0),
                GeoPoint(20.0, -170.0),
                GeoPoint(20.0, 170.0),
            ),
            "Dateline east",
            "Dateline west",
        )
    }

    private suspend fun combinesGeoFiltersOnOneIndex() {
        assertMatches(
            And(
                GeoWithinBox(GeoLocation.location.ref(), 52.0, 5.0, 52.2, 5.2),
                GeoWithinRadius(GeoLocation.location.ref(), GeoPoint(52.0907, 5.1214), 40_000.0),
            ),
            "Utrecht",
        )
    }

    private suspend fun combinesGeoIndexWithOrdinaryFilter() {
        val box = GeoWithinBox(GeoLocation.location.ref(), 52.0, 4.0, 53.0, 6.0)
        val namedUtrecht = Equals(GeoLocation.name.ref() with "Utrecht")

        assertMatches(box, "Utrecht", "Amsterdam")
        assertMatches(And(box, namedUtrecht), "Utrecht")
        assertMatches(And(namedUtrecht, box), "Utrecht")
    }

    private suspend fun assertMatches(filter: IsFilter, vararg names: String) {
        val response = dataStore.execute(GeoLocation.scan(where = filter))
        assertIs<FetchByIndexScan>(response.dataFetchType)
        assertEquals(names.toSet(), response.values.map { it.values { name } }.toSet())
    }
}
