package maryk.datastore.shared

import kotlinx.coroutines.test.runTest
import maryk.core.clock.HLC
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.properties.exceptions.InvalidValueException
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.ChangeRequest
import maryk.core.query.requests.change
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.IsChangeResponseStatus
import maryk.core.query.responses.statuses.ValidationFail
import maryk.core.properties.types.Bytes
import maryk.core.properties.types.Key
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.get
import maryk.core.query.responses.AtomicFailureCode
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.ValuesResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private object ClockRangeRecord : RootDataModel<ClockRangeRecord>()

private object FirstGuardRecord : RootDataModel<FirstGuardRecord>() {
    val value by string(1u)
}

private object SecondGuardRecord : RootDataModel<SecondGuardRecord>() {
    val value by string(1u)
}

class TransactionVersionRangeTest {
    private val key = Key<ClockRangeRecord>(ByteArray(16))

    @Test
    fun guardRebindingStaysWithTheLatestEffectiveWriteForEachRecord() = runTest {
        val sharedBytes = ByteArray(16)
        val first = Key<FirstGuardRecord>(sharedBytes)
        val sibling = Key<FirstGuardRecord>(ByteArray(16) { 1 })
        val otherModel = Key<SecondGuardRecord>(sharedBytes)
        fun update(key: Key<FirstGuardRecord>, expected: ULong, value: String) =
            FirstGuardRecord.change(key.change(Change(FirstGuardRecord.value.ref() with value), lastVersion = expected))
        fun updateOther(expected: ULong, value: String) =
            SecondGuardRecord.change(otherModel.change(Change(SecondGuardRecord.value.ref() with value), lastVersion = expected))
        val members = listOf(
            update(first, 11uL, "a"),
            update(sibling, 12uL, "b"),
            updateOther(13uL, "c"),
            update(first, 41uL, "a"),
            update(first, 41uL, "d"),
            update(sibling, 42uL, "e"),
            updateOther(43uL, "f"),
            update(first, 41uL, "stale guard"),
            update(first, 45uL, "must not run after rejection"),
        )
        val expectedGuards = listOf<ULong?>(11uL, 12uL, 13uL, 101uL, 101uL, 102uL, 103uL, 41uL)
        val dispatchedGuards = mutableListOf<ULong?>()
        val request = TransactionRequest("rebind-by-model-and-key", members, stagingVersion = 40uL, commit = true)
        val abort = assertFailsWith<TransactionAbort> {
            applyTransactionMembers(request, Bytes(byteArrayOf(0)), HLC(100uL)) { member, assigned ->
                val operation = (member as ChangeRequest<*>).objects.single()
                val index = dispatchedGuards.size
                dispatchedGuards += operation.lastVersion
                assertEquals(expectedGuards[index], operation.lastVersion, "guard for member $index")
                val status: IsChangeResponseStatus<IsRootDataModel> = when (index) {
                    3 -> ChangeSuccess(101uL, emptyList()) // A no-op keeps the previous revision.
                    7 -> ValidationFail(InvalidValueException(null, "stale revision"))
                    else -> ChangeSuccess(assigned.timestamp, emptyList())
                }
                ChangeResponse(member.dataModel, listOf(status))
            }
        }
        assertEquals(expectedGuards, dispatchedGuards)
        assertEquals(TransactionStatus.Aborted, abort.response.status)
        assertEquals(7u, abort.response.failedRequestIndex)
    }

    @Test
    fun overflowingRangeRejectsBeforeApplyingAnyMember() = runTest {
        for (commit in listOf(false, true)) {
            for (offset in 2uL..4uL) {
                val request = TransactionRequest("overflow-$commit", List(3) { ClockRangeRecord.get(key) }, commit = commit)
                var applied = 0
                val abort = assertFailsWith<TransactionAbort> {
                    applyTransactionMembers(request, Bytes(byteArrayOf(0)), HLC(ULong.MAX_VALUE - offset)) { _, _ ->
                        applied++
                        ValuesResponse(ClockRangeRecord, emptyList())
                    }
                }
                assertEquals(TransactionStatus.Aborted, abort.response.status)
                assertEquals(AtomicFailureCode.InvalidState, abort.response.failure?.code)
                assertEquals(0, applied)
            }
        }
    }

    @Test
    fun lastSafeRangeKeepsEveryOperationOrdered() = runTest {
        val request = TransactionRequest("last-range", List(3) { ClockRangeRecord.get(key) })
        val versions = mutableListOf<ULong>()
        val response = applyTransactionMembers(request, Bytes(byteArrayOf(0)), HLC(ULong.MAX_VALUE - 5uL)) { _, version ->
            versions += version.timestamp
            ValuesResponse(ClockRangeRecord, emptyList())
        }
        assertEquals(listOf(ULong.MAX_VALUE - 4uL, ULong.MAX_VALUE - 3uL, ULong.MAX_VALUE - 2uL), versions)
        assertEquals(ULong.MAX_VALUE - 2uL, response.version)
    }
}
