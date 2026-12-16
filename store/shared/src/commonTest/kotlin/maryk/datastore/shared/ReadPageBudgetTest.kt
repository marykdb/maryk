package maryk.datastore.shared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.SimpleMarykModel

class ReadPageBudgetTest {
    @Test
    fun rootStringsChargeBothHeadersAndOnlyShareResidentPayloads() {
        val key = Key<SimpleMarykModel>(byteArrayOf(1))
        val text = "haha"
        val row = ValuesWithMetaData(key, SimpleMarykModel.create { value with text }, 1uL, 1uL, false)
        val bytes = 128 + key.size + estimatedCacheValueBytes(text).toInt()
        assertFalse(ReadPageBudget(bytes).record(row))
        assertTrue(ReadPageBudget(bytes + 1).record(row))
        assertTrue(ReadPageBudget(bytes, sharedStrings = true).record(row))
        assertFalse(ReadPageBudget(128 + key.size + 32, sharedStrings = true).record(row))
    }

    @Test
    fun exactAndOversizedRowsEndThePageWithoutOverflow() {
        val budget = ReadPageBudget()
        assertTrue(budget.record(DEFAULT_READ_PAGE_BYTES - 1L))
        assertFalse(budget.record(1))
        assertTrue(budget.isFull)
        assertFalse(ReadPageBudget().record(Long.MAX_VALUE))
    }

    @Test
    fun largeProjectedValuesEndThePageEvenWhenNested() {
        val key = Key<AnyValueSetIndexModel>(ByteArray(16))
        val values = AnyValueSetIndexModel.create {
            name with "small"
            setValues with setOf("x".repeat(DEFAULT_READ_PAGE_BYTES))
        }
        assertFalse(ReadPageBudget().record(ValuesWithMetaData(key, values, 1uL, 1uL, false)))
    }
}
