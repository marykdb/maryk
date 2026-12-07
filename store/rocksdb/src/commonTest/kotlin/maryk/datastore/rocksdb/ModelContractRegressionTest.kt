package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.ModelContractRegressionCases
import maryk.datastore.test.assertWirePrecisionFilters
import maryk.datastore.test.filterWirePrecisionModels
import maryk.datastore.test.modelContractModels
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes
import maryk.createTestDBFolder

class ModelContractRegressionTest {
    @Test
    fun comparisonsUseTheStoredAndTransportedPrecision() = runTest(timeout = 3.minutes) {
        val store = RocksDBDataStore.open(
            relativePath = createTestDBFolder("wire-precision"),
            dataModelsById = filterWirePrecisionModels,
            keepAllVersions = true,
        )
        try {
            assertWirePrecisionFilters(store)
        } finally {
            store.close()
        }
    }

    private val cases = ModelContractRegressionCases { name ->
        RocksDBDataStore.open(
            relativePath = createTestDBFolder(name),
            keepAllVersions = true, keepUpdateHistoryIndex = true, dataModelsById = modelContractModels,
        )
    }

    @Test
    fun requestFieldsBelongToTheirModel() = runTest(timeout = 3.minutes) {
        cases.requestFieldsBelongToTheirModel()
    }

    @Test
    fun collectionChecksUseCompleteValuesAndRejectMissingProperties() = runTest(timeout = 3.minutes) {
        cases.collectionChecksUseCompleteValuesAndRejectMissingProperties()
    }

    @Test
    fun variableLengthBoundariesKeepExactUpperAndStrictLowerSemantics() = runTest(timeout = 3.minutes) {
        cases.variableLengthBoundariesKeepExactUpperAndStrictLowerSemantics()
    }

    @Test
    fun historyMatchesIndependentCompositeIndexModel() = runTest(timeout = 3.minutes) {
        cases.historyMatchesIndependentCompositeIndexModel()
    }

    @Test
    fun inclusiveCompositeDateBoundaryPagesInBothDirections() = runTest(timeout = 3.minutes) {
        cases.inclusiveCompositeDateBoundaryPagesInBothDirections()
    }

    @Test
    fun collectionReplacementSurvivesTransactionAndAtomicTransport() = runTest(timeout = 3.minutes) {
        cases.collectionReplacementSurvivesTransactionAndAtomicTransport()
    }
}
