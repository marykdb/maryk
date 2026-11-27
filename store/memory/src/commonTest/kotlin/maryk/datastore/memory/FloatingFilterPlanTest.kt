package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.datastore.test.FloatingFilterPlanRecord
import maryk.datastore.test.assertFloatingFilterPlanEquivalence
import maryk.datastore.test.assertOrderedFloatingIndexBoundaries
import maryk.test.supportsRawNaNPayloads
import kotlin.test.Test

class FloatingFilterPlanTest {
    @Test
    fun rawFloatingEqualityDoesNotDependOnTheExecutionPlan() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to FloatingFilterPlanRecord), keepAllVersions = true)
        try {
            assertFloatingFilterPlanEquivalence(store, includeDistinctNaNPayloads = supportsRawNaNPayloads)
        } finally { store.close() }
    }

    @Test
    fun orderedFloatingIndexBoundaries() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to FloatingFilterPlanRecord), keepAllVersions = true)
        try {
            assertOrderedFloatingIndexBoundaries(store, includeDistinctNaNPayloads = supportsRawNaNPayloads)
        } finally { store.close() }
    }
}
