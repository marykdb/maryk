package maryk.datastore.test

import kotlinx.datetime.LocalDateTime
import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.AggregationsResponse
import maryk.core.aggregations.metric.Max
import maryk.core.aggregations.metric.MaxResponse
import maryk.core.aggregations.metric.Min
import maryk.core.aggregations.metric.MinResponse
import maryk.core.exceptions.RequestException
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.properties.types.Key
import maryk.core.query.filters.Equals
import maryk.core.query.filters.ValueIn
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Order.Companion.ascending
import maryk.core.query.orders.Order.Companion.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.Log
import maryk.test.models.Severity.DEBUG
import maryk.test.models.Severity.ERROR
import maryk.test.models.Severity.INFO
import kotlin.test.assertFailsWith
import kotlin.test.expect

class DataStoreScanTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val keys = mutableListOf<Key<Log>>()
    private var lowestVersion = ULong.MAX_VALUE

    override val allTests = mapOf(
        "executeSimpleScanRequest" to ::executeSimpleScanRequest,
        "executeSimpleScanWithAggregationRequest" to ::executeSimpleScanWithAggregationRequest,
        "executeSimpleScanRequestReverseOrder" to ::executeSimpleScanRequestReverseOrder,
        "executeSimpleScanReverseOrderFromAbsentStartKey" to ::executeSimpleScanReverseOrderFromAbsentStartKey,
        "executeScanRequestWithLimit" to ::executeScanRequestWithLimit,
        "executeScanRequestWithToVersion" to ::executeScanRequestWithToVersion,
        "executeScanRequestWithSelect" to ::executeScanRequestWithSelect,
        "executeSimpleScanFilterRequest" to ::executeSimpleScanFilterRequest,
        "executeBoundedScansInPrimaryKeyOrder" to ::executeBoundedScansInPrimaryKeyOrder,
        "executeSimpleScanFilterExactMatchRequest" to ::executeSimpleScanFilterExactMatchRequest,
        "executeSimpleScanFilterExactWrongMatchRequest" to ::executeSimpleScanFilterExactWrongMatchRequest
    )

    private val logs = arrayOf(
        Log("Something happened", timestamp = LocalDateTime(2018, 11, 14, 11, 22, 33, 40000000)),
        Log("Something else happened", DEBUG, LocalDateTime(2018, 11, 14, 12, 0, 0, 0)),
        Log("Something REALLY happened", timestamp = LocalDateTime(2018, 11, 14, 12, 33, 22, 111000000)),
        Log("WRONG", ERROR, LocalDateTime(2018, 11, 14, 13, 0, 2, 0))
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            Log.add(*logs)
        )
        addResponse.statuses.forEach { status ->
            val response = assertStatusIs<AddSuccess<Log>>(status)
            keys.add(response.key)
            if (response.version < lowestVersion) {
                // Add lowest version for scan test
                lowestVersion = response.version
            }
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            Log.delete(*keys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        keys.clear()
        lowestVersion = ULong.MAX_VALUE
    }

    private suspend fun executeSimpleScanRequest() {
        val scanResponse = dataStore.execute(
            Log.scan(startKey = keys[2])
        )

        expect(3) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.ASC,
            startKey = byteArrayOf(127, -1, -1, -92, 19, -23, -19, 127, -112, 0, 1),
            stopKey = null
        )) { scanResponse.dataFetchType }

        // Mind that Log is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(logs[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[1].let {
            expect(logs[1]) { it.values }
            expect(keys[1]) { it.key }
        }
        scanResponse.values[2].let {
            expect(logs[0]) { it.values }
            expect(keys[0]) { it.key }
        }
    }

    private suspend fun executeSimpleScanWithAggregationRequest() {
        val scanResponse = dataStore.execute(
            Log.scan(
                startKey = keys[2],
                aggregations = Aggregations(
                    "last" to Max(
                        Log.ref { timestamp }
                    ),
                    "first" to Min(
                        Log.ref { timestamp }
                    )
                )
            )
        )

        expect(3) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.ASC,
            startKey = byteArrayOf(127, -1, -1, -92, 19, -23, -19, 127, -112, 0, 1),
            stopKey = null
        )) { scanResponse.dataFetchType }

        expect(
            AggregationsResponse(
                "last" to MaxResponse(
                    Log.ref { timestamp }, LocalDateTime(2018, 11, 14, 12, 33, 22, 111000000)
                ),
                "first" to MinResponse(
                    Log.ref { timestamp }, LocalDateTime(2018, 11, 14, 11, 22, 33, 40000000)
                )
            )
        ) {
            scanResponse.aggregations
        }
    }

    private suspend fun executeSimpleScanRequestReverseOrder() {
        val scanResponse = dataStore.execute(
            Log.scan(startKey = keys[2], order = descending)
        )

        expect(2) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.DESC,
            startKey = byteArrayOf(127, -1, -1, -92, 19, -23, -19, 127, -112, 0, 1),
            stopKey = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        )) { scanResponse.dataFetchType }

        // Mind that Log is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(logs[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[1].let {
            expect(logs[3]) { it.values }
            expect(keys[3]) { it.key }
        }
    }

    private suspend fun executeSimpleScanReverseOrderFromAbsentStartKey() {
        val absentStart = Log.key(keys[2].bytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() })
        val scanResponse = dataStore.execute(
            Log.scan(startKey = absentStart, order = descending)
        )

        expect(2) { scanResponse.values.size }

        scanResponse.values[0].let {
            expect(logs[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[1].let {
            expect(logs[3]) { it.values }
            expect(keys[3]) { it.key }
        }
    }

    private suspend fun executeScanRequestWithLimit() {
        val scanResponse = dataStore.execute(
            Log.scan(startKey = keys[2], limit = 1u)
        )

        expect(1) { scanResponse.values.size }

        // Mind that Log is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(logs[2]) { it.values }
            expect(keys[2]) { it.key }
        }
    }

    private suspend fun executeScanRequestWithToVersion() {
        if (dataStore.keepAllVersions) {
            val scanResponse = dataStore.execute(
                Log.scan(startKey = keys[2], toVersion = lowestVersion - 1uL)
            )

            expect(0) { scanResponse.values.size }
            expect(FetchByTableScan(
                direction = Direction.ASC,
                startKey = byteArrayOf(127, -1, -1, -92, 19, -23, -19, 127, -112, 0, 1),
                stopKey = null
            )) { scanResponse.dataFetchType }
        } else {
            assertFailsWith<RequestException> {
                dataStore.execute(
                    Log.scan(startKey = keys[2], toVersion = lowestVersion - 1uL)
                )
            }
        }
    }

    private suspend fun executeScanRequestWithSelect() {
        val scanResponse = dataStore.execute(
            Log.scan(
                startKey = keys[2],
                select = Log.graph {
                    listOf(
                        timestamp,
                        severity
                    )
                }
            )
        )

        expect(3) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.ASC,
            startKey = byteArrayOf(127, -1, -1, -92, 19, -23, -19, 127, -112, 0, 1),
            stopKey = null
        )) { scanResponse.dataFetchType }

        // Mind that Log is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(
                Log.create {
                    severity with INFO
                    timestamp with LocalDateTime(2018, 11, 14, 12, 33, 22, 111000000)
                }
            ) { it.values }
            expect(keys[2]) { it.key }
        }
    }

    private suspend fun executeSimpleScanFilterRequest() {
        val scanResponse = dataStore.execute(
            Log.scan(
                where = Equals(
                    Log.message.ref() with "Something else happened"
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.ASC,
            startKey = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            stopKey = null
        )) { scanResponse.dataFetchType }

        scanResponse.values[0].let {
            expect(logs[1]) { it.values }
            expect(keys[1]) { it.key }
        }
    }

    private suspend fun executeSimpleScanFilterExactMatchRequest() {
        val scanResponse = dataStore.execute(
            Log.scan(
                where = Equals(
                    Log.severity.ref() with INFO,
                    Log.timestamp.ref() with LocalDateTime(2018, 11, 14, 11, 22, 33, 40000000),
                    Log.message.ref() with "Something happened"
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(FetchByKey) { scanResponse.dataFetchType }

        scanResponse.values[0].let {
            expect(logs[0]) { it.values }
            expect(keys[0]) { it.key }
        }
    }

    private suspend fun executeBoundedScansInPrimaryKeyOrder() {
        // Both instants in the first millisecond identify the same physical key.
        val timestamps = ValueIn(Log.timestamp.ref() with setOf(
            LocalDateTime(2018, 11, 14, 12, 0, 0, 1),
            LocalDateTime(2018, 11, 14, 12, 0, 0, 999_999),
            LocalDateTime(2018, 11, 14, 11, 22, 33, 40_000_000),
        ))
        expect(listOf(keys[1], keys[0])) {
            dataStore.execute(Log.scan(where = timestamps, order = ascending, limit = 2u)).values.map { it.key }
        }
        expect(listOf(keys[0], keys[1])) {
            dataStore.execute(Log.scan(where = timestamps, order = descending)).values.map { it.key }
        }
        val info = Equals(Log.severity.ref() with INFO)
        val exact = Equals(Log.severity.ref() with INFO, Log.timestamp.ref() with LocalDateTime(2018, 11, 14, 12, 33, 22, 111000000))
        val ordered = dataStore.execute(Log.scan(where = info, order = descending, limit = 1u))
        expect(listOf(keys[0])) { ordered.values.map { it.key } }
        // Both boundaries sort between the two INFO records. The first is DEBUG, the second is absent.
        val absent = Log.key(keys[1].bytes.also { it[it.lastIndex] = (it.last() + 1).toByte() })
        for (boundary in listOf(keys[1], absent)) {
            expect(listOf(keys[0])) {
                dataStore.execute(Log.scan(where = info, order = ascending, startKey = boundary)).values.map { it.key }
            }
            expect(listOf(keys[2])) {
                dataStore.execute(Log.scan(where = info, order = descending, startKey = boundary)).values.map { it.key }
            }
        }
        expect(listOf(keys[2])) {
            dataStore.execute(Log.scan(where = exact, order = descending, startKey = keys[0])).values.map { it.key }
        }
        expect(emptyList()) {
            dataStore.execute(Log.scan(where = exact, order = descending, startKey = keys[2], includeStart = false)).values
        }
    }

    private suspend fun executeSimpleScanFilterExactWrongMatchRequest() {
        val scanResponse = dataStore.execute(
            Log.scan(
                where = Equals(
                    Log.severity.ref() with INFO,
                    Log.timestamp.ref() with LocalDateTime(2018, 11, 14, 11, 22, 33, 40000000),
                    Log.message.ref() with "WRONG happened"
                )
            )
        )

        expect(0) { scanResponse.values.size }
        expect(FetchByKey) { scanResponse.dataFetchType }
    }
}
