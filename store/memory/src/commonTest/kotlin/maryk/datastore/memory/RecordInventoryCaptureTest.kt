package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.TransactionRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.createCursor
import maryk.core.query.requests.scan
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.TransactionResponse
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.TransactionalDataStore
import maryk.datastore.shared.readVerifiedExportRecord
import maryk.datastore.shared.withVerifiedRecordInventory
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertCurrentInventoryRejectsSameRevisionReplacement
import maryk.datastore.test.assertHistoryBackupVerifiesTheExportedRevisions
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private object InventoryFirst : RootDataModel<InventoryFirst>() {
    val label by string(1u)
}

private object InventorySecond : RootDataModel<InventorySecond>() {
    val label by string(1u)
}

class RecordInventoryCaptureTest {
    private val models: Map<UInt, IsRootDataModel> = mapOf(1u to InventoryFirst, 2u to InventorySecond)

    @Test
    fun lastAdmittedVersionRemainsExportableWithoutAdvancingTheClock() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        try {
            val model = InventoryFirst
            val values = model.create { label with "last" }
            val version = ULong.MAX_VALUE - 2uL
            store.processUpdate(UpdateResponse(model, AdditionUpdate(model.key(values), version, version, 0, false, values)))
            var delivered = 0
            store.withVerifiedRecordInventory {
                scan(model, version, 1u, filterSoftDeleted = false) { delivered += it.size }
            }
            assertEquals(1, delivered)
            store.readVerifiedExportRecord { byteArrayOf(1) }
        } finally {
            store.close()
        }
    }

    @Test
    fun anAdvertisedButBrokenRevisionCannotSilentlyDisableExportVerification() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        try {
            val row = assertIs<AddSuccess<*>>(store.execute(InventoryFirst.add(
                InventoryFirst.create { label with "captured" },
            )).statuses.single())
            for (failAt in 1..2) {
                var revisions = 0
                val broken = object : IsDataStore by store, TransactionalDataStore by store {
                    override suspend fun executeTransaction(request: TransactionRequest): TransactionResponse {
                        if (++revisions != failAt) return store.executeTransaction(request)
                        return if (failAt == 1) TransactionResponse(TransactionStatus.Staged, version = row.version)
                            else TransactionResponse(TransactionStatus.Aborted, message = "revision unavailable")
                    }
                }
                assertFailsWith<RequestException> {
                    broken.withVerifiedRecordInventory {
                        scan(InventoryFirst, row.version, 1u, filterSoftDeleted = false) {}
                    }
                }
                revisions = 0
                assertFailsWith<RequestException> { broken.readVerifiedExportRecord { byteArrayOf(1) } }
            }
            val unversioned = object : IsDataStore by store {}
            var reads = 0
            unversioned.readVerifiedExportRecord { reads++; byteArrayOf(1) }
            assertEquals(2, reads)
        } finally {
            store.close()
        }
    }

    @Test
    fun recordRecheckCanUseAnEncoderWithAReusableBuffer() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = models)
        try {
            val unversioned = object : IsDataStore by store {}
            val buffer = ByteArray(1)
            var reads = 0
            assertFailsWith<RequestException> {
                unversioned.readVerifiedExportRecord { buffer.also { it[0] = (++reads).toByte() } }
            }
            assertEquals(2, reads)
            val captured = unversioned.readVerifiedExportRecord { buffer }
            buffer[0] = 3
            assertContentEquals(byteArrayOf(2), captured)
        } finally {
            store.close()
        }
    }

    @Test
    fun aRepeatableCursorGapCannotPassTwoIdenticalScans() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = models)
        try {
            for (name in listOf("first", "second", "third")) {
                store.execute(InventoryFirst.add(InventoryFirst.create { label with name }))
            }
            val rows = store.execute(InventoryFirst.scan(allowTableScan = true)).values
            val skipping = object : IsDataStore by store {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP {
                    val query = request as ScanRequest<InventoryFirst>
                    val page = store.execute(query)
                    return (if (query.cursor == null) page.copy(nextCursor = query.createCursor(rows[1].key, null)) else page) as RP
                }
            }
            var delivered = 0
            assertFailsWith<RequestException> {
                skipping.withVerifiedRecordInventory {
                    scan(InventoryFirst, null, 1u, filterSoftDeleted = false) { delivered += it.size }
                }
            }
            assertEquals(0, delivered)
        } finally {
            store.close()
        }
    }

    @Test
    fun oversizedScanPagesAreRejectedBeforeDelivery() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = models)
        try {
            store.execute(InventoryFirst.add(InventoryFirst.create { label with "one" }, InventoryFirst.create { label with "two" }))
            val unbounded = object : IsDataStore by store {
                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(request: RQ): RP =
                    if (request is ScanRequest<*>) store.execute(InventoryFirst.scan(limit = 2u, allowTableScan = true)) as RP
                    else store.execute(request)
            }
            var delivered = 0
            assertFailsWith<RequestException> {
                unbounded.withVerifiedRecordInventory {
                    scan(InventoryFirst, null, 1u, filterSoftDeleted = false) { delivered += it.size }
                }
            }
            assertEquals(0, delivered)
        } finally {
            store.close()
        }
    }

    @Test
    fun historyBackupRejectsAReplacementWithTheSameHeadAndRevisionNumbers() = runTest {
        for (replace in listOf(false, true)) {
            val store = InMemoryDataStore.open(keepAllVersions = true, dataModelsById = mapOf(1u to LaggedSnapshotRecord))
            try {
                assertHistoryBackupVerifiesTheExportedRevisions(store, replace)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun currentCaptureRejectsAReplacementAtTheSameRecordRevisions() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = mapOf(1u to LaggedSnapshotRecord))
        try {
            assertCurrentInventoryRejectsSameRevisionReplacement(store)
        } finally {
            store.close()
        }
    }

    @Test
    fun currentCaptureRejectsAModelThatChangesAfterItsPageWasRead() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = models)
        try {
            val first = assertIs<AddSuccess<InventoryFirst>>(
                store.execute(InventoryFirst.add(InventoryFirst.create { label with "captured" })).statuses.single(),
            )
            assertIs<AddSuccess<InventorySecond>>(
                store.execute(InventorySecond.add(InventorySecond.create { label with "second model" })).statuses.single(),
            )

            val failure = assertFailsWith<RequestException> {
                store.withVerifiedRecordInventory {
                    scan(InventoryFirst, null, 1u, filterSoftDeleted = false) {
                        assertEquals(first.version, it.single().lastVersion)
                    }
                    val changed = store.execute(InventoryFirst.change(first.key.change(
                        Change(InventoryFirst.label.ref() with "changed after its page"),
                    )))
                    assertIs<ChangeSuccess<InventoryFirst>>(changed.statuses.single())
                    scan(InventorySecond, null, 1u, filterSoftDeleted = false) {}
                }
            }
            assertContains(failure.message.orEmpty(), "changed during capture")
        } finally {
            store.close()
        }
    }

    @Test
    fun historicalCaptureCanVerifyAnUnchangedCutoffAfterNewWrites() = runTest {
        val store = InMemoryDataStore.open(dataModelsById = models, keepAllVersions = true)
        try {
            val first = assertIs<AddSuccess<InventoryFirst>>(
                store.execute(InventoryFirst.add(InventoryFirst.create { label with "captured" })).statuses.single(),
            )
            val second = assertIs<AddSuccess<InventorySecond>>(
                store.execute(InventorySecond.add(InventorySecond.create { label with "second model" })).statuses.single(),
            )
            val cutoff = maxOf(first.version, second.version)
            store.withVerifiedRecordInventory {
                scan(InventoryFirst, cutoff, 1u, filterSoftDeleted = false) {
                    assertEquals(first.version, it.single().lastVersion)
                }
                val changed = assertIs<ChangeSuccess<InventoryFirst>>(store.execute(InventoryFirst.change(first.key.change(
                    Change(InventoryFirst.label.ref() with "after the cutoff"),
                ))).statuses.single())
                assertTrue(changed.version > cutoff)
                scan(InventorySecond, cutoff, 1u, filterSoftDeleted = false) {
                    assertEquals(second.version, it.single().lastVersion)
                }
            }
        } finally {
            store.close()
        }
    }
}
