package maryk.datastore.rocksdb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.createTestDBFolder
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.NormalizedChangesPerson
import maryk.datastore.test.assertNormalizedLiveScan
import maryk.datastore.test.assertNormalizedLiveScanChanges
import maryk.datastore.test.normalizedLiveScanModels
import maryk.deleteFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class NormalizedLiveScanTest {
    @Test
    fun scanMaintainsNormalizedMembership() = runTest {
        withStore { assertNormalizedLiveScan(it, useUpdates = false) }
    }

    @Test
    fun scanUpdatesMaintainsNormalizedMembership() = runTest {
        withStore { assertNormalizedLiveScan(it, useUpdates = true) }
    }

    @Test
    fun scanChangesDeliversRowsMatchingItsNormalizedIndex() = runTest {
        withStore { assertNormalizedLiveScanChanges(it) }
    }

    @Test
    fun normalizedIndexPagesMaterializeOriginalValuesAndRevisions() = runTest {
        withStore { store ->
            val model = NormalizedChangesPerson
            val surname = model.surname.ref()
            val added = listOf("García López", "GARCÍA LÓPEZ").map { spelling ->
                assertIs<AddSuccess<NormalizedChangesPerson>>(store.execute(model.add(model.create {
                    this.surname with spelling
                    firstName with "Ana"
                    labels with listOf("label")
                })).statuses.single())
            }
            val where = Equals(surname with "garcia lopez")
            val order = surname.ascending()
            val first = store.execute(model.scan(where = where, order = order, limit = 1u))
            val second = store.execute(model.scan(
                where = where,
                order = order,
                limit = 1u,
                cursor = assertNotNull(first.nextCursor),
            ))
            assertIs<FetchByIndexScan>(first.dataFetchType)
            assertIs<FetchByIndexScan>(second.dataFetchType)
            val rows = listOf(first.values.single(), second.values.single()).associateBy { it.key }
            assertEquals(added.map { it.key }.toSet(), rows.keys)
            for ((status, spelling) in added.zip(listOf("García López", "GARCÍA LÓPEZ"))) {
                val row = rows.getValue(status.key)
                assertEquals(spelling, row.values { this.surname })
                assertEquals(status.version, row.firstVersion)
                assertEquals(status.version, row.lastVersion)
                assertEquals(store.execute(model.get(status.key)).values.single(), row)
            }
        }
    }

    private suspend fun withStore(block: suspend (IsDataStore) -> Unit) = withContext(Dispatchers.Default) {
        val directory = createTestDBFolder("normalized-live-scan")
        try {
            val store = RocksDBDataStore.open(
                relativePath = directory, dataModelsById = normalizedLiveScanModels, keepAllVersions = true,
            )
            try {
                block(store)
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(directory)
        }
    }
}
