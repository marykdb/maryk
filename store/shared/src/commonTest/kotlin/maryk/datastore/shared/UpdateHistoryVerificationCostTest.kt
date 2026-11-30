package maryk.datastore.shared

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.toByteArray
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.core.query.requests.ScanUpdateHistoryRequest
import maryk.core.query.requests.scanUpdateHistory
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.lib.extensions.compare.compareTo
import maryk.test.models.Log
import maryk.test.models.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateHistoryVerificationCostTest {
    @Test
    fun verifyingPageTwoDoesNotRepeatThePrimaryAuditOrWalkOlderHistory() = runTest {
        val small = countContinuationReads(512)
        val large = countContinuationReads(65_536)
        assertEquals(small, large, "Older unrelated revisions must not increase page-two verification work")
        assertTrue(large in 1..300, "Verified $large rows for a 100-event page")
    }

    @Test
    fun tiedRevisionAcrossRangeBoundaryKeepsOnlyVerifiedUnreadHistory() = runTest {
        val firstKey = Log.key(ByteArray(Log.Meta.keyByteSize) { 1 })
        val secondKey = Log.key(ByteArray(Log.Meta.keyByteSize) { 2 })
        val reference = List(260) { index ->
            val version = 500uL - (if (index >= 128) index - 1 else index).toULong()
            ChangeUpdate(if (index == 128) secondKey else firstKey, version, 0, emptyList())
        }
        fun identity(update: ChangeUpdate<Log>) = (ULong.MAX_VALUE - update.version).toByteArray() + update.key.bytes
        var present = reference
        var erasureRevision: Bytes? = null
        val readIndex: UpdateHistoryIndexRows = { start, end, checkEligibility, visit ->
            for (event in present) {
                val row = identity(event)
                if ((start == null || row >= start) && (end == null || row < end)) {
                    val eligibility = if (checkEligibility?.invoke(row) == true) UpdateHistoryIndexEligibility.Record
                        else UpdateHistoryIndexEligibility.Excluded
                    visit(row, false, eligibility, ByteArray(16) { 1 })
                }
            }
        }
        val integrity = UpdateHistoryScanIntegrity()
        suspend fun page(request: ScanUpdateHistoryRequest<Log>, after: Int): UpdatesResponse<Log> {
            val paging = UpdateHistoryPaging(request, requiresIndexVerification = true)
            val window = integrity.prepare(1u, request, paging, erasureRevision, null, null, readIndex) { true }
            val actual = present.filter { identity(it) > identity(reference[after]) }.take(paging.scanLimit.toInt())
            return integrity.completePage(request, paging, window, actual, erasureRevision, null, null, readIndex)
        }

        val request = Log.scanUpdateHistory(limit = 128u)
        val firstPaging = UpdateHistoryPaging(request, requiresIndexVerification = true)
        val window = integrity.prepare(1u, request, firstPaging, null, null, null, readIndex) { true }
        val first = integrity.completePage(request, firstPaging, window, reference.take(129), null, null, null, readIndex)
        assertEquals(reference.take(128), first.updates)
        val continuation = request.copy(cursor = assertNotNull(first.nextCursor), limit = 132u)
        assertEquals(reference[127].version, reference[128].version)

        present = reference.drop(1)
        erasureRevision = Bytes(byteArrayOf(1))
        val continued = page(continuation, 127)
        assertEquals(reference.drop(128), continued.updates)
        assertNull(continued.nextCursor)

        present = present - reference[128]
        erasureRevision = Bytes(byteArrayOf(2))
        assertFailsWith<StorageException> { page(continuation, 127) }
    }

    private suspend fun countContinuationReads(size: Int): Int {
        val timestamp = LocalDateTime(2026, 1, 1, 0, 0)
        val subject = Log.key(Log("subject", timestamp = timestamp))
        val other = Log.key(Log("other", Severity.ERROR, timestamp))
        // The newest 201 events are identical in both fixtures, including the second page's lookahead.
        val updates = List(size) { index ->
            ChangeUpdate(if (index < 201) subject else other, 100_000uL - index.toULong(), 0, emptyList())
        }
        val rows = updates.map { (ULong.MAX_VALUE - it.version).toByteArray() + it.key.bytes }
        var indexRowsRead = 0
        var primaryAudits = 0
        val readIndex: UpdateHistoryIndexRows = { start, end, eligible, visit ->
            val found = if (start == null) 0 else rows.binarySearch { row -> row compareTo start }
            val startIndex = if (found >= 0) found else -found - 1
            for (i in startIndex until rows.size) {
                val row = rows[i]
                if (end != null && row >= end) break
                indexRowsRead++
                val match = if (eligible?.invoke(row) == true) UpdateHistoryIndexEligibility.Record
                    else UpdateHistoryIndexEligibility.Excluded
                visit(row, false, match, null)
            }
        }
        val integrity = UpdateHistoryScanIntegrity()
        suspend fun page(request: ScanUpdateHistoryRequest<Log>, startIndex: Int): UpdatesResponse<Log> {
            val paging = UpdateHistoryPaging(request, requiresIndexVerification = true)
            val window = integrity.prepare(1u, request, paging, null, null, null, readIndex) {
                primaryAudits++
                true
            }
            val entries = updates.subList(startIndex, startIndex + paging.scanLimit.toInt())
            return integrity.completePage(request, paging, window, entries, null, null, null, readIndex)
        }

        val request = Log.scanUpdateHistory(limit = 100u)
        val cursor = assertNotNull(page(request, 0).nextCursor)
        assertEquals(1, primaryAudits)
        assertTrue(indexRowsRead >= size, "Page one must establish coverage for the requested window")
        indexRowsRead = 0
        assertEquals(updates.subList(100, 200), page(request.copy(cursor = cursor), 100).updates)
        assertEquals(1, primaryAudits, "A valid continuation should reuse the initial primary audit")
        return indexRowsRead
    }
}
