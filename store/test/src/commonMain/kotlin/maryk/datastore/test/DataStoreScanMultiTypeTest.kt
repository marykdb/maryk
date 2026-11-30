package maryk.datastore.test

import kotlinx.datetime.LocalDateTime
import maryk.core.aggregations.Aggregations
import maryk.core.aggregations.AggregationsResponse
import maryk.core.aggregations.metric.Sum
import maryk.core.aggregations.metric.SumResponse
import maryk.core.aggregations.metric.ValueCount
import maryk.core.aggregations.metric.ValueCountResponse
import maryk.core.models.graph
import maryk.core.properties.definitions.IsPropertyDefinition
import maryk.core.properties.enum.invoke
import maryk.core.properties.references.IsPropertyReference
import maryk.core.properties.types.Key
import maryk.core.properties.types.invoke
import maryk.core.query.ValueRange
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Range
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Order.Companion.descending
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.ComplexModel
import maryk.test.models.EmbeddedMarykModel
import maryk.test.models.LengthMeasurement
import maryk.test.models.LengthMeasurement.lengthInCm
import maryk.test.models.MarykTypeEnum
import maryk.test.models.Measurement
import maryk.test.models.MeasurementType
import maryk.test.models.WeightMeasurement
import maryk.test.models.WeightMeasurement.weightInKg
import kotlin.test.expect

class DataStoreScanMultiTypeTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val keys = mutableListOf<Key<Measurement>>()
    private var lowestVersion = ULong.MAX_VALUE
    private var highestVersion = ULong.MIN_VALUE

    override val allTests = mapOf(
        "executeSimpleScanRequest" to ::executeSimpleScanRequest,
        "executeSimpleScanRequestReverseOrder" to ::executeSimpleScanRequestReverseOrder,
        "executeScanRequestWithLimit" to ::executeScanRequestWithLimit,
        "resumeHistoricMultiTypeScanOneRecordAtATime" to ::resumeHistoricMultiTypeScanOneRecordAtATime,
        "executeScanRequestWithSelect" to ::executeScanRequestWithSelect,
        "executeSimpleScanFilterRequest" to ::executeSimpleScanFilterRequest,
        "executeSimpleScanFilterOnIndexRequest" to ::executeSimpleScanFilterOnIndexRequest,
        "executeScanOnTypeIndexRequest" to ::executeScanOnTypeIndexRequest,
        "aggregatesOnlyActiveSimpleType" to { assertAggregatesOnlyActiveSimpleType(dataStore) },
    )

    private val measurements = arrayOf(
        Measurement.create {
            this.timestamp with LocalDateTime(2023, 11, 14, 11, 22, 33, 40000000)
            this.measurement with MeasurementType.Weight(
                WeightMeasurement.create { weightInKg with 80u }
            )
        },
        Measurement.create {
            this.timestamp with LocalDateTime(2023, 11, 14, 12, 0, 0, 0)
            this.measurement with MeasurementType.Length(
                LengthMeasurement.create { lengthInCm with 181u }
            )
        },
        Measurement.create {
            this.timestamp with LocalDateTime(2023, 11, 14, 12, 33, 22, 111000000)
            this.measurement with MeasurementType.Weight(
                WeightMeasurement.create { weightInKg with 78u }
            )
        },
        Measurement.create {
            this.timestamp with LocalDateTime(2023, 11, 14, 13, 0, 2, 0)
            this.measurement with MeasurementType.Length(
                LengthMeasurement.create { lengthInCm with 180u }
            )
        },
        Measurement.create {
            this.timestamp with LocalDateTime(2023, 11, 14, 14, 0, 2, 0)
            this.measurement with MeasurementType.Number(220u)
        },
        Measurement.create {
            this.timestamp with LocalDateTime(2023, 11, 14, 15, 0, 2, 0)
            this.measurement with MeasurementType.Number(231u)
        },
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            Measurement.add(*measurements)
        )
        addResponse.statuses.forEach { status ->
            val response = assertStatusIs<AddSuccess<Measurement>>(status)
            keys.add(response.key)
            if (response.version < lowestVersion) {
                // Add lowest version for scan test
                lowestVersion = response.version
            }
            highestVersion = maxOf(highestVersion, response.version)
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            Measurement.delete(*keys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        keys.clear()
        lowestVersion = ULong.MAX_VALUE
        highestVersion = ULong.MIN_VALUE
    }

    private suspend fun executeSimpleScanRequest() {
        val scanResponse = dataStore.execute(
            Measurement.scan(startKey = keys[2])
        )

        expect(3) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.ASC,
            startKey = byteArrayOf(*keys[2].bytes),
            stopKey = null,
        )) { scanResponse.dataFetchType }

        // Mind that Measurement is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(measurements[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[1].let {
            expect(measurements[1]) { it.values }
            expect(keys[1]) { it.key }
        }
        scanResponse.values[2].let {
            expect(measurements[0]) { it.values }
            expect(keys[0]) { it.key }
        }
    }

    private suspend fun executeSimpleScanRequestReverseOrder() {
        val scanResponse = dataStore.execute(
            Measurement.scan(startKey = keys[2], order = descending)
        )

        expect(4) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.DESC,
            startKey = byteArrayOf(*keys[2].bytes),
            stopKey = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
        )) { scanResponse.dataFetchType }

        // Mind that Measurement is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(measurements[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[1].let {
            expect(measurements[3]) { it.values }
            expect(keys[3]) { it.key }
        }
        scanResponse.values[2].let {
            expect(measurements[4]) { it.values }
            expect(keys[4]) { it.key }
        }
        scanResponse.values[3].let {
            expect(measurements[5]) { it.values }
            expect(keys[5]) { it.key }
        }
    }

    private suspend fun executeScanOnTypeIndexRequest() {
        val numberReference = Measurement.ref { measurement.simpleAtType(MeasurementType.Number) }
        val scanResponse = dataStore.execute(
            Measurement.scan(
                where = Equals(
                    numberReference with 220u.toUShort()
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(FetchByIndexScan(
            index = numberReference.referenceStorageByteArray.bytes,
            direction = Direction.ASC,
            startKey = byteArrayOf(0, -36),
            stopKey = byteArrayOf(0, -35),
        )) { scanResponse.dataFetchType }

        // Mind that Measurement is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(measurements[4]) { it.values }
            expect(keys[4]) { it.key }
        }
    }

    private suspend fun executeScanRequestWithLimit() {
        val scanResponse = dataStore.execute(
            Measurement.scan(startKey = keys[2], limit = 1u)
        )

        expect(1) { scanResponse.values.size }

        // Mind that Measurement is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(measurements[2]) { it.values }
            expect(keys[2]) { it.key }
        }
    }

    private suspend fun resumeHistoricMultiTypeScanOneRecordAtATime() {
        if (!dataStore.keepAllVersions) return

        val fullResult = dataStore.execute(
            Measurement.scan(toVersion = highestVersion)
        )
        val pagedKeys = mutableListOf<Key<Measurement>>()
        var cursor: ScanCursor? = null
        do {
            val page = dataStore.execute(
                Measurement.scan(
                    toVersion = highestVersion,
                    cursor = cursor,
                    limit = 1u,
                )
            )
            if (page.values.isEmpty()) {
                expect(null) { page.nextCursor }
                break
            }
            expect(1) { page.values.size }
            pagedKeys += page.values.single().key
            cursor = page.nextCursor
        } while (cursor != null)

        expect(fullResult.values.map { it.key }) { pagedKeys }
    }

    private suspend fun executeScanRequestWithSelect() {
        val scanResponse = dataStore.execute(
            Measurement.scan(
                startKey = keys[2],
                select = Measurement.graph {
                    listOf(measurement)
                }
            )
        )

        expect(3) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.ASC,
            startKey = byteArrayOf(*keys[2].bytes),
            stopKey = null,
        )) { scanResponse.dataFetchType }

        // Mind that Log is sorted in reverse, so it goes back in time going forward
        scanResponse.values[0].let {
            expect(
                Measurement.create {
                    measurement with MeasurementType.Weight(
                        WeightMeasurement.create { weightInKg with 78u }
                    )
                }
            ) { it.values }
            expect(keys[2]) { it.key }
        }
    }

    private suspend fun executeSimpleScanFilterRequest() {
        val scanResponse = dataStore.execute(
            Measurement.scan(
                where = Equals(
                    Measurement.ref { measurement::typeRef } with MeasurementType.Weight,
                )
            )
        )

        expect(2) { scanResponse.values.size }
        expect(FetchByTableScan(
            direction = Direction.ASC,
            startKey = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            stopKey = null,
        )) { scanResponse.dataFetchType }

        // Reverse order
        scanResponse.values[0].let {
            expect(measurements[2]) { it.values }
            expect(keys[2]) { it.key }
        }

        scanResponse.values[1].let {
            expect(measurements[0]) { it.values }
            expect(keys[0]) { it.key }
        }
    }

    private suspend fun executeSimpleScanFilterOnIndexRequest() {
        val scanResponse = dataStore.execute(
            Measurement.scan(
                where = Range(
                    Measurement.ref { measurement.withType(MeasurementType.Length) { lengthInCm } } with ValueRange(170u, 180u),
                ),
                order = Measurement.ref { measurement.withType(MeasurementType.Length) { lengthInCm } }.ascending()
            )
        )

        expect(1) { scanResponse.values.size }
        expect(FetchByIndexScan(
            index = byteArrayOf(26, 17, 21, 9),
            direction = Direction.ASC,
            startKey = byteArrayOf(0, -86),
            stopKey = byteArrayOf(0, -75),
        )) { scanResponse.dataFetchType }

        // Reverse order
        scanResponse.values[0].let {
            expect(measurements[3]) { it.values }
            expect(keys[3]) { it.key }
        }
    }
}

/** A simple branch contributes a value only when its type is active at the requested revision. */
suspend fun assertAggregatesOnlyActiveSimpleType(dataStore: IsDataStore) {
    @Suppress("UNCHECKED_CAST")
    val number = ComplexModel.ref { multi simpleAtType MarykTypeEnum.T2 }
        as IsPropertyReference<Int, IsPropertyDefinition<Int>, *>
    val aggregations = Aggregations("count" to ValueCount(number), "sum" to Sum(number))
    val select = ComplexModel.graph { listOf(mapStringString) }
    val added = assertStatusIs<AddSuccess<ComplexModel>>(
        dataStore.execute(ComplexModel.add(ComplexModel.create {
            multi with MarykTypeEnum.T2(6)
            mapStringString with mapOf("kept" to "selected")
        })).statuses.single()
    )
    val key = added.key

    suspend fun assertRevision(version: ULong?, expected: Int?) {
        val stats = AggregationsResponse(
            "count" to ValueCountResponse(number, if (expected == null) 0uL else 1uL),
            "sum" to SumResponse(number, expected),
        )
        val get = dataStore.execute(ComplexModel.get(key, select = select, toVersion = version, aggregations = aggregations))
        val scan = dataStore.execute(ComplexModel.scan(
            startKey = key,
            select = select,
            toVersion = version,
            aggregations = aggregations,
            limit = 1u,
            allowTableScan = true,
        ))
        for (response in listOf(get, scan)) {
            expect(key) { response.values.single().key }
            expect(ComplexModel.create { mapStringString with mapOf("kept" to "selected") }) {
                response.values.single().values
            }
            expect(stats) { response.aggregations }
        }
    }

    try {
        assertRevision(null, 6)
        val simple = assertStatusIs<ChangeSuccess<ComplexModel>>(dataStore.execute(ComplexModel.change(
            key.change(Change(ComplexModel.multi.ref() with MarykTypeEnum.T1("other")))
        )).statuses.single())
        assertRevision(null, null)
        assertStatusIs<ChangeSuccess<ComplexModel>>(dataStore.execute(ComplexModel.change(
            key.change(Change(ComplexModel.multi.ref() with MarykTypeEnum.T3 {
                value with "nested"
            }))
        )).statuses.single())
        assertRevision(null, null)
        if (dataStore.keepAllVersions) {
            assertRevision(added.version, 6)
            assertRevision(simple.version, null)
        }
        val deleted = assertStatusIs<ChangeSuccess<ComplexModel>>(dataStore.execute(ComplexModel.change(
            key.change(Change(ComplexModel.multi.ref() with null))
        )).statuses.single())
        assertRevision(null, null)
        if (dataStore.keepAllVersions) assertRevision(deleted.version, null)
    } finally {
        assertStatusIs<DeleteSuccess<ComplexModel>>(dataStore.execute(
            ComplexModel.delete(key, hardDelete = true)
        ).statuses.single())
    }
}
