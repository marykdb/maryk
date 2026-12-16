package maryk.datastore.shared

import kotlinx.coroutines.channels.Channel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import maryk.core.exceptions.RequestException
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.scan
import maryk.test.models.SimpleMarykModel

class ScanResultBufferTest {
    private val request = SimpleMarykModel.scan(limit = 3u, toVersion = 2uL)
    private val row = ValuesWithMetaData(
        Key<SimpleMarykModel>(byteArrayOf(1)), SimpleMarykModel.create { value with "ha" }, 1uL, 2uL, false,
    )

    @Test
    fun transfersOnlyValidatedPrefixesAndFallsBackWhenCollectorIsBusy() {
        val output = Channel<List<ValuesWithMetaData<SimpleMarykModel>>>(1)
        val budget = ReadPageBudget(1)
        val result = ScanResultBuffer(request, output, budget)
        val rows = mutableListOf(row)
        result.added(rows)
        assertTrue(rows.isEmpty())
        assertFalse(budget.isFull)

        val second = row.copy(key = Key(byteArrayOf(2)))
        rows += second
        result.added(rows)
        assertTrue(budget.isFull)
        assertEquals(2u, result.count)
        assertEquals(listOf(row), output.tryReceive().getOrThrow())
        assertEquals(listOf(second), rows)
        output.close()
    }

    @Test
    fun invalidRevisionCannotReachTheCollector() {
        val output = Channel<List<ValuesWithMetaData<SimpleMarykModel>>>(1)
        val result = ScanResultBuffer(request, output, ReadPageBudget(1))
        assertFailsWith<RequestException> { result.added(mutableListOf(row.copy(lastVersion = 3uL))) }
        assertTrue(output.tryReceive().isFailure)
        output.close()
    }
}
