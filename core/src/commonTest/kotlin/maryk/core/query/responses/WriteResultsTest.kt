package maryk.core.query.responses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import maryk.core.models.key
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.AlreadyExists
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.statuses.DoesNotExist
import maryk.core.query.responses.statuses.RequestFail
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.query.responses.statuses.VersionMismatch
import maryk.test.models.SimpleMarykModel

class WriteResultsTest {
    private val model = SimpleMarykModel
    private val key = model.key(ByteArray(model.Meta.keyByteSize))

    @Test
    fun successesHaveTheConcreteRequestType() {
        val add = AddSuccess(key, 1uL, emptyList())
        val change = ChangeSuccess<SimpleMarykModel>(2uL, null)
        val delete = DeleteSuccess<SimpleMarykModel>(3uL)
        val added: AddSuccess<SimpleMarykModel> = AddResponse(model, listOf(add)).requireSingleSuccess()
        val changed: ChangeSuccess<SimpleMarykModel> = ChangeResponse(model, listOf(change)).requireSingleSuccess()
        val deleted: DeleteSuccess<SimpleMarykModel> = DeleteResponse(model, listOf(delete)).requireSingleSuccess()
        assertSame(add, added)
        assertSame(change, changed)
        assertSame(delete, deleted)
        assertEquals(listOf(add), AddResponse(model, listOf(add)).requireAllSuccessful())
        assertEquals(listOf(change), ChangeResponse(model, listOf(change)).requireAllSuccessful())
        assertEquals(listOf(delete), DeleteResponse(model, listOf(delete)).requireAllSuccessful())
    }

    @Test
    fun partialBatchesRetainPositionsAndOriginalStatuses() {
        val first = ChangeSuccess<SimpleMarykModel>(1uL, null)
        val second = ChangeSuccess<SimpleMarykModel>(2uL, null)
        val stale = ValidationFail<SimpleMarykModel>(VersionMismatch(1uL, 3uL), "private input")
        val invalid = RequestFail<SimpleMarykModel>("private input")
        val result = ChangeResponse(model, listOf(first, stale, second, invalid))
        assertEquals(listOf(first, second), result.successes)
        assertEquals(listOf(1, 3), result.failures.map { it.index })
        val error = assertFailsWith<WriteFailedException> { result.requireAllSuccessful() }
        assertEquals(result.failures, error.failures)
        assertSame(stale, error.failures.first().status)
        assertSame(invalid, error.failures.last().status)
        assertFalse(error.message.orEmpty().contains("private input"))
        assertFailsWith<IllegalStateException> { result.requireSingleSuccess() }

        val add = AddResponse(model, listOf(AlreadyExists(key)))
        assertEquals(emptyList(), add.successes)
        assertEquals(add.failures, assertFailsWith<WriteFailedException> { add.requireSingleSuccess() }.failures)
        val delete = DeleteResponse(model, listOf(DoesNotExist(key)))
        assertEquals(emptyList(), delete.successes)
        assertEquals(delete.failures, assertFailsWith<WriteFailedException> { delete.requireSingleSuccess() }.failures)
        val empty = DeleteResponse(model, emptyList())
        assertEquals(emptyList(), empty.requireAllSuccessful())
        assertFailsWith<IllegalStateException> { empty.requireSingleSuccess() }
    }
}
