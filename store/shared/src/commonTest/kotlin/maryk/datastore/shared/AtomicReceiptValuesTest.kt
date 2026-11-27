package maryk.datastore.shared

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.key
import maryk.core.query.changes.IncMapAddition
import maryk.core.query.changes.IncMapChange
import maryk.core.query.changes.IncMapKeyAdditions
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.get
import maryk.core.query.requests.change
import maryk.core.query.responses.AddResponse
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class AtomicReceiptValuesTest {
    @Test
    fun responseRestorationPreservesExplicitValuesAndChecksMissingOnes() {
        val reference = TestMarykModel.ref { incMap }
        val request = TransactionRequest("restore-values", listOf(TestMarykModel.change(
            TestMarykModel.key(ByteArray(TestMarykModel.Meta.keyByteSize)).change(
                IncMapChange(reference.change(listOf("first")), reference.change(listOf("second"))),
            ),
        )))
        fun response(keys: List<UInt>) = TransactionResponse(TransactionStatus.Committed, listOf(
            ChangeResponse(TestMarykModel, listOf(ChangeSuccess<TestMarykModel>(10uL, listOf(
                IncMapAddition(
                    IncMapKeyAdditions(reference, listOf(1u), listOf("explicit")),
                    IncMapKeyAdditions(reference, keys),
                ),
            )))),
        ))
        val restored = restoreTransactionGeneratedValues(response(listOf(2u)), request)
        val status = (restored.responses.single() as ChangeResponse<*>).statuses.single() as ChangeSuccess<*>
        val additions = (status.changes!!.single() as IncMapAddition).additions
        assertEquals(listOf("explicit"), additions[0].addedValues)
        assertEquals(listOf("second"), additions[1].addedValues)
        assertFailsWith<RequestException> { restoreTransactionGeneratedValues(response(listOf(2u, 3u)), request) }
    }

    @Test
    fun durableReceiptOmitsGeneratedValuesAndRestoresEachExactOperation() = runTest {
        val first = "request-only-secret-first-739214"
        val second = "request-only-secret-second-532194"
        val reference = TestMarykModel.ref { incMap }
        val request = TransactionRequest("private-inc-map-receipt", listOf(TestMarykModel.change(
            TestMarykModel.key(ByteArray(TestMarykModel.Meta.keyByteSize)).change(
                IncMapChange(reference.change(addValues = listOf(first))),
                IncMapChange(reference.change(addValues = listOf(second))),
            ),
        )))
        val response = TransactionResponse(TransactionStatus.Committed, listOf(ChangeResponse(TestMarykModel,
            listOf(ChangeSuccess<TestMarykModel>(100uL, listOf(IncMapAddition(
                IncMapKeyAdditions(reference, listOf(42u), listOf(first)),
                IncMapKeyAdditions(reference, listOf(43u), listOf(second)),
            )))),
        )))
        val codec = AtomicReceiptCodec(mapOf(1u to TestMarykModel))
        val fingerprint = codec.transactionFingerprint(request)
        val receipt = codec.transactionReceipt(fingerprint, response)
        assertFalse(receipt.decodeToString().contains(first))
        assertFalse(receipt.decodeToString().contains(second))
        val replay = codec.replayTransaction(receipt, fingerprint, request)
        val status = (replay.responses.single() as ChangeResponse<*>).statuses.single() as ChangeSuccess<*>
        val additions = status.changes!!.filterIsInstance<IncMapAddition>().single().additions
        assertEquals(listOf(first), additions[0].addedValues)
        assertEquals(listOf(second), additions[1].addedValues)
    }

    @Test
    fun currentReceiptRequiresEveryGeneratedAllocationInRequestOrder() = runTest {
        val model = TestMarykModel
        val reference = model.ref { incMap }
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val request = TransactionRequest("generated-allocation-shape", listOf(model.change(key.change(
            IncMapChange(reference.change(addValues = listOf("first", "second"))),
            IncMapChange(reference.change(addValues = emptyList())),
            IncMapChange(reference.change(addValues = listOf("third"))),
        ))), commit = true)
        val codec = AtomicReceiptCodec(mapOf(1u to model))
        val fingerprint = codec.transactionFingerprint(request)
        val first = IncMapKeyAdditions(reference, listOf(42u, 43u))
        val second = IncMapKeyAdditions(reference, listOf(44u))
        fun replay(vararg generated: IncMapKeyAdditions<*, *>) = codec.replayTransaction(
            codec.transactionReceipt(fingerprint, TransactionResponse(TransactionStatus.Committed, listOf(
                ChangeResponse(model, listOf(ChangeSuccess(100uL, listOf(IncMapAddition(*generated))))),
            ))), fingerprint, request,
        )
        val committed = replay(first, second)
        val status = (committed.responses.single() as ChangeResponse<*>).statuses.single() as ChangeSuccess<*>
        val allocations = (status.changes!!.single() as IncMapAddition).additions
        assertEquals<List<List<Any>?>>(listOf(listOf(42u, 43u), listOf(44u)), allocations.map { it.addedKeys })
        assertEquals(listOf(listOf("first", "second"), listOf("third")), allocations.map { it.addedValues })
        assertFailsWith<RequestException> { replay() }
        assertFailsWith<RequestException> { replay(first) }
        assertFailsWith<RequestException> { replay(second, first) }
        assertFailsWith<RequestException> { replay(first.copy(addedKeys = listOf(42u, 42u)), second) }
        assertFailsWith<RequestException> { replay(first.copy(addedKeys = listOf(43u, 42u)), second) }
        assertFailsWith<RequestException> { replay(first, second.copy(addedKeys = listOf(43u))) }
    }

    @Test
    fun matchingRequestFingerprintDoesNotAdmitAnIncompleteOrMisdirectedReceipt() = runTest {
        val model = SimpleMarykModel
        val firstKey = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        val secondKey = model.key(ByteArray(model.Meta.keyByteSize) { 2 })
        val first = model.add(firstKey to model.create { value with "ha first" })
        val second = model.add(secondKey to model.create { value with "ha second" })
        val request = TransactionRequest("receipt-shape", listOf(first, model.get(firstKey), second), commit = true)
        val codec = AtomicReceiptCodec(mapOf(1u to model))
        val fingerprint = codec.transactionFingerprint(request)
        val firstReply = AddResponse(model, listOf(AddSuccess(firstKey, 10uL, emptyList())))
        val secondReply = AddResponse(model, listOf(AddSuccess(secondKey, 12uL, emptyList())))
        val committed = TransactionResponse(TransactionStatus.Committed, listOf(firstReply, secondReply), version = 12uL)
        assertEquals(committed, codec.replayTransaction(codec.transactionReceipt(fingerprint, committed), fingerprint, request))

        val invalid = listOf(
            committed.copy(responses = listOf(firstReply)),
            committed.copy(responses = listOf(secondReply, firstReply)),
            committed.copy(responses = listOf(firstReply, secondReply.copy(statuses = emptyList()))),
            committed.copy(responses = listOf(firstReply, ChangeResponse(model, listOf(ChangeSuccess(12uL, null))))),
            committed.copy(status = TransactionStatus.Staged),
        )
        for (receipt in invalid) {
            assertFailsWith<RequestException> {
                codec.replayTransaction(codec.transactionReceipt(fingerprint, receipt), fingerprint, request)
            }
        }
    }
}
