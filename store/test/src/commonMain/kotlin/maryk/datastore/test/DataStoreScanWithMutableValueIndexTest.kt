package maryk.datastore.test

import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.Direction
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.ModelV2ExtraIndex
import maryk.test.models.SimpleMarykModel
import kotlin.test.expect

class DataStoreScanWithMutableValueIndexTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val keys = mutableListOf<Key<ModelV2ExtraIndex>>()
    private var lowestVersion = ULong.MAX_VALUE

    override val allTests = mapOf(
        "executeScanOnAscendingIndexRequest" to ::executeScanOnAscendingIndexRequest,
        "executeScanChangesOnDescendingIndexRequest" to ::executeScanOnDescendingIndexRequest,
        "executeScanOnDescendingIndexNoStartKeyRequest" to ::executeScanOnDescendingIndexNoStartKeyRequest,
        "resumeCursorAfterBoundaryIndexValueChanges" to ::resumeCursorAfterBoundaryIndexValueChanges,
        "historicStartKeyUsesIndexValueAtRequestedVersion" to ::historicStartKeyUsesIndexValueAtRequestedVersion,
    )

    private val objects = arrayOf(
        ModelV2ExtraIndex.create { value with "ha1"; newNumber with 5 },
        ModelV2ExtraIndex.create { value with "ha2"; newNumber with 2 },
        ModelV2ExtraIndex.create { value with "ha3"; newNumber with 7 },
        ModelV2ExtraIndex.create { value with "ha4"; newNumber with 1 },
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            ModelV2ExtraIndex.add(*objects)
        )
        addResponse.statuses.forEach { status ->
            val response = assertStatusIs<AddSuccess<ModelV2ExtraIndex>>(status)
            keys.add(response.key)
            if (response.version < lowestVersion) {
                // Add lowest version for scan test
                lowestVersion = response.version
            }
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            ModelV2ExtraIndex.delete(*keys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        keys.clear()
        lowestVersion = ULong.MAX_VALUE
    }

    private suspend fun executeScanOnAscendingIndexRequest() {
        val changeResult = dataStore.execute(
            ModelV2ExtraIndex.change(
                keys[2].change(Change(ModelV2ExtraIndex.ref { newNumber } with 99))
            )
        )

        var versionAfterChange = 0uL
        for (status in changeResult.statuses) {
            assertStatusIs<ChangeSuccess<SimpleMarykModel>>(status).apply {
                versionAfterChange = this.version
            }
        }

        val scanResponse = dataStore.execute(
            ModelV2ExtraIndex.scan(startKey = keys[1], order = ModelV2ExtraIndex.ref { newNumber }.ascending())
        )

        expect(3) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = byteArrayOf(10, 17),
            startKey = byteArrayOf(-128, 0, 0, 2, 4, *keys[1].bytes),
            stopKey = byteArrayOf(),
        )) { scanResponse.dataFetchType }

        scanResponse.values[0].apply {
            expect(keys[1]) { key }
        }
        scanResponse.values[1].apply {
            expect(keys[0]) { key }
        }
        scanResponse.values[2].apply {
            expect(keys[2]) { key }
        }

        if (dataStore.keepAllVersions) {
            val historicScanResponse = dataStore.execute(
                ModelV2ExtraIndex.scan(
                    startKey = keys[1],
                    order = ModelV2ExtraIndex.ref { newNumber }.ascending(),
                    toVersion = versionAfterChange - 1uL // Before the change
                )
            )

            expect(3) { historicScanResponse.values.size }

            historicScanResponse.values[0].apply {
                expect(keys[1]) { key }
            }
            historicScanResponse.values[1].apply {
                expect(keys[0]) { key }
            }
            historicScanResponse.values[2].apply {
                expect(keys[2]) { key }
            }
        }
    }

    private suspend fun executeScanOnDescendingIndexRequest() {
        val scanResponse = dataStore.execute(
            ModelV2ExtraIndex.scan(startKey = keys[1], order = ModelV2ExtraIndex.ref { newNumber }.descending())
        )

        expect(2) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.DESC,
            index = byteArrayOf(10, 17),
            startKey = byteArrayOf(-128, 0, 0, 2, 4, *keys[1].bytes),
            stopKey = byteArrayOf(),
        )) { scanResponse.dataFetchType }

        scanResponse.values[0].apply {
            expect(keys[1]) { key }
        }
        scanResponse.values[1].apply {
            expect(keys[3]) { key }
        }
    }

    private suspend fun executeScanOnDescendingIndexNoStartKeyRequest() {
        val scanResponse = dataStore.execute(
            ModelV2ExtraIndex.scan(order = ModelV2ExtraIndex.ref { newNumber }.descending())
        )

        expect(4) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.DESC,
            index = byteArrayOf(10, 17),
            startKey = byteArrayOf(),
            stopKey = byteArrayOf(),
        )) { scanResponse.dataFetchType }

        scanResponse.values[0].apply {
            expect(keys[2]) { key }
        }
        scanResponse.values[1].apply {
            expect(keys[0]) { key }
        }
        scanResponse.values[2].apply {
            expect(keys[1]) { key }
        }
        scanResponse.values[3].apply {
            expect(keys[3]) { key }
        }
    }

    private suspend fun historicStartKeyUsesIndexValueAtRequestedVersion() {
        if (!dataStore.keepAllVersions) return
        val model = ModelV2ExtraIndex
        val index = model.ref { newNumber }
        val changed = assertStatusIs<ChangeSuccess<ModelV2ExtraIndex>>(dataStore.execute(model.change(
            keys[1].change(Change(index with 100)),
        )).statuses.single())

        for ((order, expected) in listOf(
            index.ascending() to listOf(keys[0], keys[2]),
            index.descending() to listOf(keys[3]),
        )) {
            val response = dataStore.execute(model.scan(
                startKey = keys[1], includeStart = false, toVersion = changed.version - 1uL, order = order,
            ))
            expect(expected) { response.values.map { it.key } }
        }
    }

    private suspend fun resumeCursorAfterBoundaryIndexValueChanges() {
        val order = ModelV2ExtraIndex.ref { newNumber }.ascending()
        val firstPage = dataStore.execute(
            ModelV2ExtraIndex.scan(order = order, limit = 2u)
        )

        expect(listOf(keys[3], keys[1])) { firstPage.values.map { it.key } }
        val cursor = checkNotNull(firstPage.nextCursor)

        dataStore.execute(
            ModelV2ExtraIndex.change(
                keys[1].change(Change(ModelV2ExtraIndex.ref { newNumber } with 100))
            )
        ).statuses.forEach {
            assertStatusIs<ChangeSuccess<*>>(it)
        }

        val secondPage = dataStore.execute(
            ModelV2ExtraIndex.scan(order = order, limit = 10u, cursor = cursor)
        )

        expect(listOf(keys[0], keys[2])) { secondPage.values.map { it.key } }
        expect(null) { secondPage.nextCursor }
    }
}
