package io.maryk.app.state

import io.maryk.app.config.StoreConnector
import io.maryk.app.data.ImportPartialFailure
import io.maryk.app.data.ImportResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import maryk.core.models.IsRootDataModel
import maryk.core.query.responses.statuses.ServerFail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppStateScanConfigTest {
    @Test
    fun deleteSubmissionGuardRejectsDuplicateUntilCompletion() {
        val guard = DeleteSubmissionGuard()

        assertTrue(guard.tryStart())
        assertFalse(guard.tryStart())
        assertTrue(guard.isDeleting)

        guard.complete()

        assertFalse(guard.isDeleting)
        assertTrue(guard.tryStart())
    }

    @Test
    fun invalidatingAnActiveScanClearsBusyStateAndRejectsItsCompletion() {
        val scanBusyState = ScanBusyState()

        val scan = scanBusyState.start()

        assertTrue(scanBusyState.cancel())
        assertFalse(scanBusyState.isScanning)
        assertFalse(scanBusyState.complete(scan))
    }

    @Test
    fun delayedScanAPaginationCompletionDoesNotClearScanBBusyState() = runBlocking {
        val scanBusyState = ScanBusyState()
        val allowScanACompletion = CompletableDeferred<Unit>()

        val scanA = scanBusyState.start()
        val scanB = scanBusyState.start()

        val completedScanA = async {
            allowScanACompletion.await()
            scanBusyState.complete(scanA)
        }

        allowScanACompletion.complete(Unit)

        assertFalse(completedScanA.await())

        assertTrue(scanBusyState.isScanning)

        assertTrue(scanBusyState.complete(scanB))

        assertFalse(scanBusyState.isScanning)
    }

    @Test
    fun parseScanToVersionTrimsBlankAndValidValues() {
        assertNull(parseScanToVersion(""))
        assertNull(parseScanToVersion("  "))
        assertEquals(123uL, parseScanToVersion(" 123 "))
    }

    @Test
    fun parseScanToVersionRejectsInvalidValues() {
        listOf("abc", "-1", "1.2").forEach { value ->
            assertFailsWith<IllegalArgumentException> {
                parseScanToVersion(value)
            }
        }
    }

    @Test
    fun invalidTimeTravelInputDoesNotResolveToLiveVersion() {
        val state = BrowserState(StoreConnector(), CoroutineScope(SupervisorJob()))

        state.updateTimeTravelEnabled(true)
        state.updateTimeTravelDate("not-a-date")

        assertEquals("Time travel error: enter a valid date and time.", state.timeTravelInputError)
        assertEquals("Time travel error: enter a valid date and time.", state.scanStatus)
        val error = assertFailsWith<IllegalStateException> {
            state.currentTimeTravelVersion()
        }
        assertEquals("Time travel error: enter a valid date and time.", error.message)
    }

    @Test
    fun timeTravelRejectsMalformedSecondsAndExcessTimeComponents() {
        val state = BrowserState(StoreConnector(), CoroutineScope(SupervisorJob()))
        state.updateTimeTravelEnabled(true)
        state.updateTimeTravelDate("2026-06-01")

        for (invalid in listOf("12:00:xx", "12:00:12:34", "12:00:005", "::")) {
            state.updateTimeTravelTime(invalid)
            assertEquals("Time travel error: enter a valid date and time.", state.timeTravelInputError, invalid)
            assertFailsWith<IllegalStateException>(invalid) { state.currentTimeTravelVersion() }
        }

        state.updateTimeTravelTime("1200")
        val minuteEnd = state.currentTimeTravelVersion()
        assertTrue(minuteEnd != null)
        state.updateTimeTravelTime("12:00:59")
        assertEquals(minuteEnd, state.currentTimeTravelVersion())
    }

    @Test
    fun deleteStatusReportsPerRecordFailure() {
        val result = formatDeleteStatus(
            label = "Example abc",
            hardDelete = false,
            status = ServerFail<IsRootDataModel>("version mismatch"),
        )

        assertEquals("Delete failed: version mismatch", result.message)
        assertEquals(false, result.success)
    }

    @Test
    fun migrationCancellationReportsThatTheModelStaysBlockedUntilReopen() {
        assertEquals(
            "Migration cancel accepted. The model remains blocked until the store is reopened.",
            formatMigrationControlMessage("cancel", accepted = true),
        )
    }

    @Test
    fun partialImportReportsCommittedRecordsAndRefreshesTheBrowser() {
        val state = BrowserState(StoreConnector(), CoroutineScope(SupervisorJob()))
        val refreshGeneration = state.scanGeneration
        val partial = ImportPartialFailure(
            outcome = ImportResult(imported = 3, failed = 1),
            cause = IllegalStateException("destination unavailable"),
        )

        state.reportPartialImport(partial)

        assertEquals("Imported 3 records.", state.exportToastMessage)
        assertEquals(
            "Import stopped after 3 confirmed imports and 1 rejected records. destination unavailable",
            state.lastActionMessage,
        )
        assertEquals(refreshGeneration + 1, state.scanGeneration)
    }
}
