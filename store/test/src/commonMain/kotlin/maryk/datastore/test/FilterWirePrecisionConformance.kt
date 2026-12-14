package maryk.datastore.test

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.dateTime
import maryk.core.properties.definitions.GeoPointDefinition
import maryk.core.properties.definitions.StringDefinition
import maryk.core.properties.definitions.TimeDefinition
import maryk.core.properties.definitions.decimal
import maryk.core.properties.definitions.geoPoint
import maryk.core.properties.definitions.index.GeoHash
import maryk.core.properties.definitions.map
import maryk.core.properties.definitions.set
import maryk.core.properties.definitions.time
import maryk.core.properties.types.Decimal
import maryk.core.properties.types.GeoPoint
import maryk.core.properties.types.TimePrecision
import maryk.core.query.ValueRange
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Exists
import maryk.core.query.filters.GeoWithinBox
import maryk.core.query.filters.GeoWithinRadius
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.GreaterThanEquals
import maryk.core.query.filters.LessThan
import maryk.core.query.filters.LessThanEquals
import maryk.core.query.filters.Range
import maryk.core.query.filters.ValueIn
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.datastore.shared.IsDataStore
import kotlin.test.assertEquals
import kotlin.test.assertIs

object FilterWirePrecisionRecord : RootDataModel<FilterWirePrecisionRecord>(
    indexes = { listOf(FilterWirePrecisionRecord.stamp.ref(), GeoHash(FilterWirePrecisionRecord.location.ref(), 40u), FilterWirePrecisionRecord.amount.ref()) },
) {
    val stamp by dateTime(1u, precision = TimePrecision.MILLIS)
    val clock by time(2u)
    val location by geoPoint(3u)
    val labels by map(4u, keyDefinition = GeoPointDefinition(), valueDefinition = StringDefinition(), required = false)
    val times by set(5u, valueDefinition = TimeDefinition(), required = false)
    val amount by decimal(6u, scale = 2u)
}

val filterWirePrecisionModels = mapOf(1u to FilterWirePrecisionRecord)

suspend fun assertWirePrecisionFilters(store: IsDataStore, transport: IsDataStore = store) {
    val model = FilterWirePrecisionRecord
    val original = LocalDateTime(1969, 12, 31, 23, 59, 59, 999_765_432)
    val next = LocalDateTime(1970, 1, 1, 0, 0, 0)
    val clockInput = LocalTime(2, 5, 7, 981_432_001)
    val point = GeoPoint(52.064893567, 5.130968379)
    val keys = store.execute(model.add(
        model.create {
            stamp with original
            clock with clockInput
            location with point
            labels with mapOf(point to "primary")
            times with setOf(clockInput)
            amount with Decimal.parse("1.20")
        },
        model.create {
            stamp with next
            clock with LocalTime(2, 5, 8)
            location with GeoPoint(53.0, 5.0)
            amount with Decimal.parse("1.21")
        },
    )).statuses.map { assertIs<AddSuccess<FilterWirePrecisionRecord>>(it).key }
    val first = setOf(keys[0])
    val second = setOf(keys[1])
    val timestamp = model.stamp.ref()
    val geo = model.location.ref()
    val orderedFilters = listOf(
        Equals(timestamp with original) to first,
        LessThan(timestamp with original) to emptySet(),
        LessThanEquals(timestamp with original) to first,
        GreaterThan(timestamp with original) to second,
        GreaterThanEquals(timestamp with original) to keys.toSet(),
        Range(timestamp with ValueRange(original, next, inclusiveTo = false)) to first,
        ValueIn(timestamp with setOf(original)) to first,
    )
    val amount = model.amount.ref()
    val decimalFilters = listOf(
        Equals(amount with Decimal.parse("1.2")) to first,
        ValueIn(amount with setOf(Decimal.parse("1.200"))) to first,
        Range(amount with ValueRange(Decimal.parse("1.2"), Decimal.parse("2"), inclusiveFrom = false)) to second,
    )
    val geoFilters = listOf(GeoWithinBox(geo, point, point), GeoWithinRadius(geo, point, 0.0))
    val label = model.labels.at(point).ref(null)
    val time = model.times.item(clockInput).ref(null)
    for (client in listOf(store, transport).distinct()) {
        val row = client.execute(model.get(keys[0])).values.single().values
        assertEquals("primary", row[label])
        assertEquals(LocalTime(2, 5, 7), row[time])
        val allFilters = orderedFilters + decimalFilters + listOf(
            Equals(model.clock.ref() with clockInput) to first,
            Equals(geo with point) to first,
            Equals(label with "primary") to first,
            Exists(time) to first,
        ) +
            geoFilters.map { it to first }
        for ((filter, expected) in allFilters) {
            assertEquals(expected, client.execute(model.get(*keys.toTypedArray(), where = filter)).values.map { it.key }.toSet(), "Get $filter")
            assertEquals(expected, client.execute(model.scan(where = filter, allowTableScan = true)).values.map { it.key }.toSet(), "Scan $filter")
        }
        for ((filters, order) in listOf(orderedFilters to timestamp.ascending(), decimalFilters to amount.ascending())) {
            for ((filter, expected) in filters) {
                val scan = client.execute(model.scan(where = filter, order = order))
                assertIs<FetchByIndexScan>(scan.dataFetchType)
                assertEquals(expected, scan.values.map { it.key }.toSet(), "Index scan $filter")
            }
        }
        for (filter in geoFilters) {
            val scan = client.execute(model.scan(where = filter))
            assertIs<FetchByIndexScan>(scan.dataFetchType)
            assertEquals(first, scan.values.map { it.key }.toSet(), "Geographic index scan $filter")
        }
    }
    updateListenerTester(
        dataStore = transport,
        request = model.scan(where = Equals(label with "primary"), allowTableScan = true),
        responseCount = 2,
    ) { responses ->
        val opening = assertIs<InitialValuesUpdate<FilterWirePrecisionRecord>>(responses[0].await())
        assertEquals(first, opening.values.map { it.key }.toSet())
        val change = model.change(keys[1].change(Change(model.labels.ref() with mapOf(point to "primary"))))
        assertIs<ChangeSuccess<FilterWirePrecisionRecord>>(store.execute(change).statuses.single())
        val addition = assertIs<AdditionUpdate<FilterWirePrecisionRecord>>(responses[1].await())
        assertEquals(keys[1], addition.key)
        assertEquals("primary", addition.values[label])
    }
}
