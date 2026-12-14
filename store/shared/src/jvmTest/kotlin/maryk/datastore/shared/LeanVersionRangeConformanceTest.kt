package maryk.datastore.shared

import kotlinx.coroutines.test.runTest
import maryk.core.clock.HLC
import maryk.core.models.RootDataModel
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

private object LeanVersionRangeRecord : RootDataModel<LeanVersionRangeRecord>()

class LeanVersionRangeConformanceTest {
    @Test
    fun transactionDispatcherMatchesLeanVectors() = runTest {
        val vectors = checkNotNull(javaClass.getResourceAsStream("/lean/transaction-version-range.tsv"))
            .bufferedReader().use { it.readLines() }
        assertEquals("base\tcount\texpected\treadBase", vectors.first())
        check(vectors.size > 1)
        val revision = Bytes(byteArrayOf(0))
        val key = Key<LeanVersionRangeRecord>(ByteArray(16))
        for (vector in vectors.drop(1)) {
            val (base, count, expected, readBase) = vector.split('\t')
            val opening = TransactionRequest("lean-read-only", readOnly = true)
            val opened = applyTransactionMembers(opening, revision, HLC(base.toULong())) { _, _ ->
                error("An empty opening may not dispatch a member")
            }
            assertEquals(revision, opened.revision, vector)
            assertEquals(readBase.toULong(), opened.version, vector)
            val reads = List(count.toInt()) { LeanVersionRangeRecord.get(key) }
            val preview = TransactionRequest(opening.transactionId, reads, revision, opened.version, readOnly = true)
            val result = applyTransactionMembers(preview, revision, HLC(readBase.toULong())) { _, _ ->
                ValuesResponse(LeanVersionRangeRecord, emptyList())
            }
            assertEquals(reads.size, result.responses.size, vector)
            assertEquals(readBase.toULong() + count.toULong(), result.version, vector)
            for ((commit, readOnly) in listOf(false to false, true to false, true to true)) {
                val request = TransactionRequest(
                    "lean-version-range", reads, commit = commit, readOnly = readOnly,
                )
                val dispatched = mutableListOf<ULong>()
                suspend fun dispatch() = applyTransactionMembers(request, revision, HLC(base.toULong())) { _, version ->
                    dispatched += version.timestamp
                    ValuesResponse(LeanVersionRangeRecord, emptyList())
                }
                val context = "$vector, commit=$commit, readOnly=$readOnly"
                if (expected == "rejected") {
                    val error = assertFailsWith<TransactionAbort>(context) { dispatch() }
                    assertEquals(AtomicFailureCode.InvalidState, error.response.failure?.code, context)
                    assertEquals(emptyList(), dispatched, context)
                } else {
                    val response = dispatch()
                    val versions = expected.split(',').map(String::toULong)
                    assertEquals(versions, dispatched, context)
                    assertEquals(versions.last(), response.version, context)
                    assertEquals(if (commit) TransactionStatus.Committed else TransactionStatus.Staged, response.status, context)
                }
            }
        }
    }
}
