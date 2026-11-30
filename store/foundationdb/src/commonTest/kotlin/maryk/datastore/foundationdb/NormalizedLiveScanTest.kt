package maryk.datastore.foundationdb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import maryk.datastore.shared.IsDataStore
import maryk.datastore.test.assertNormalizedLiveScan
import maryk.datastore.test.assertNormalizedLiveScanChanges
import maryk.datastore.test.normalizedLiveScanModels
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class NormalizedLiveScanTest {
    @Test
    fun scanMaintainsNormalizedMembership() = runTest(timeout = 3.minutes) {
        withStore("scan") { assertNormalizedLiveScan(it, useUpdates = false) }
    }

    @Test
    fun scanUpdatesMaintainsNormalizedMembership() = runTest(timeout = 3.minutes) {
        withStore("updates") { assertNormalizedLiveScan(it, useUpdates = true) }
    }

    @Test
    fun scanChangesDeliversRowsMatchingItsNormalizedIndex() = runTest(timeout = 3.minutes) {
        withStore("changes") { assertNormalizedLiveScanChanges(it) }
    }

    private suspend fun withStore(name: String, block: suspend (IsDataStore) -> Unit) = withContext(Dispatchers.Default) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "normalized-live-scan-$name-${Random.nextInt()}"),
            dataModelsById = normalizedLiveScanModels,
            keepAllVersions = true,
        )
        try {
            block(store)
        } finally {
            store.close()
        }
    }
}
