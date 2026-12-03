package maryk.datastore.remote

import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.properties.exceptions.AlreadyExistsException
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.requests.RequestType
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.ValidationFail
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RemoteResponseRedactionTest {
    @Test
    fun writeOnlyCallerDoesNotReceivePriorIndexOrConflictingKey() = runTest {
        val index = IndexChange(listOf(IndexUpdate(Bytes(byteArrayOf(1)), Bytes(byteArrayOf(2)), Bytes(byteArrayOf(3)))))
        val owner = SimpleMarykModel.key(ByteArray(16) { 4 })
        val result = ChangeResponse(SimpleMarykModel, listOf(
            ChangeSuccess(12uL, listOf(index)),
            ValidationFail(AlreadyExistsException(SimpleMarykModel.ref { value }, owner)),
        ))
        val principal = RemoteStorePrincipal("writer")
        val writeOnly = RemoteStoreAuthorizer { it.requestType !in setOf(RequestType.Get, RequestType.GetChanges) }
        val redacted = assertIs<ChangeResponse<*>>(redactMutationResponse(result, writeOnly, principal))
        assertTrue(assertIs<ChangeSuccess<*>>(redacted.statuses[0]).changes.orEmpty().isEmpty())
        assertIs<InvalidValueException>(assertIs<ValidationFail<*>>(redacted.statuses[1]).exceptions.single())

        val readable = assertIs<ChangeResponse<*>>(redactMutationResponse(result, RemoteStoreAuthorizer { true }, principal))
        assertEquals(result, readable)
    }
}
