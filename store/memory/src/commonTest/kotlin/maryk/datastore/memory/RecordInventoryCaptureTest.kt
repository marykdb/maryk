package maryk.datastore.memory

import kotlinx.coroutines.test.runTest
import maryk.core.exceptions.RequestException
import maryk.core.models.IsRootDataModel
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.withVerifiedRecordInventory
import maryk.datastore.test.LaggedSnapshotRecord
import maryk.datastore.test.assertCurrentInventoryRejectsSameRevisionReplacement
import maryk.datastore.test.assertHistoryBackupVerifiesTheExportedRevisions
import kotlin.test.Test
import kotlin.test.assertContains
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
