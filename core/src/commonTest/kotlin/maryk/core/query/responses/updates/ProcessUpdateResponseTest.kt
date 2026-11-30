package maryk.core.query.responses.updates

import maryk.core.models.key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.DataObjectVersionedChange
import maryk.core.query.changes.ListChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.pairs.with
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.test.models.SimpleMarykModel
import maryk.test.models.TestMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal class ProcessUpdateResponseTest {
    val key1 = SimpleMarykModel.key("dR9gVdRcSPw2molM1AiOng")
    val key2 = SimpleMarykModel.key("Vc4WgX_mQHYCSEoLtfLSUQ")

    val initialItems = listOf(
        ValuesWithMetaData(
            key = key1,
            firstVersion = 1234uL,
            lastVersion = 2345uL,
            values = SimpleMarykModel.create { value with "v1" },
            isDeleted = false
        ),
        ValuesWithMetaData(
            key = key2,
            firstVersion = 3456uL,
            lastVersion = 4000uL,
            values = SimpleMarykModel.create { value with "v2" },
            isDeleted = false
        )
    )

    @Test
    fun orderedResponseCanChangeMembershipAndOrderWithoutRowEvents() {
        val response = UpdatesResponse(SimpleMarykModel, listOf(
            OrderedKeysUpdate(listOf(key2, key1), version = 30000uL),
        ))
        assertEquals(initialItems.reversed(), processUpdateResponse(response, initialItems))
        val narrowed = response.copy(updates = listOf(OrderedKeysUpdate(listOf(key2), version = 30000uL)))
        assertEquals(listOf(initialItems.last()), processUpdateResponse(narrowed, initialItems))
        assertFailsWith<NoSuchElementException> { processUpdateResponse(response, initialItems.take(1)) }
    }

    @Test
    fun legacyResponseCanReplaceAnUncachedEarlierLifetime() {
        val patch = ChangeUpdate(key1, 2uL, 0, listOf(Change(SimpleMarykModel.ref { value } with "old edit")))
        val deletion = RemovalUpdate(key1, 4uL, HardDelete)
        val completedRow = initialItems.first().copy(firstVersion = 5uL, lastVersion = 5uL)
        val replacement = AdditionUpdate(key1, 5uL, 5uL, 0, false, completedRow.values)
        val header = OrderedKeysUpdate(listOf(key1), version = 5uL)
        val legacy = UpdatesResponse(SimpleMarykModel, listOf(header, patch, deletion, replacement))

        assertEquals(listOf(completedRow), processUpdateResponse(legacy, emptyList()))
        assertEquals(emptyList(), processUpdateResponse(
            legacy.copy(updates = listOf(header.copy(keys = emptyList()), patch, deletion)), emptyList(),
        ))
        assertFailsWith<NoSuchElementException> {
            processUpdateResponse(legacy.copy(updates = listOf(header, patch)), emptyList())
        }
    }

    @Test
    fun finiteReplaySkipsCoveredEditsAndAppliesNewTiedEdits() {
        val model = TestMarykModel
        val key = model.key(ByteArray(model.Meta.keyByteSize))
        val initial = model.create { listOfString with listOf("first") }
        val cached = ValuesWithMetaData(key,
            model.create { listOfString with listOf("first", "cached") }, 1uL, 3uL, false)
        fun append(version: ULong, item: String) = ChangeUpdate(key, version, 0, listOf(
            ListChange(model.ref { listOfString }.change(addValuesToEnd = listOf(item))),
        ))
        val response = UpdatesResponse(model, listOf(
            OrderedKeysUpdate(listOf(key), version = 5uL),
            AdditionUpdate(key, 1uL, 1uL, 0, false, initial),
            append(3uL, "cached"),
            append(5uL, "next"),
            append(5uL, "tied"),
        ))
        val rows = processUpdateResponse(response, listOf(cached))
        assertEquals(listOf("first", "cached", "next", "tied"), rows.single().values { listOfString })
        assertEquals(5uL, rows.single().lastVersion)

        val withoutCreation = response.copy(updates = response.updates.filterNot { it is AdditionUpdate })
        assertEquals(rows, processUpdateResponse(withoutCreation, listOf(cached)))

        val separateRecordVersion = response.copy(updates = listOf(
            response.updates.first(),
            AdditionUpdate(key, 3uL, 1uL, 0, false, initial, recordVersion = 1uL),
        ) + response.updates.drop(2))
        assertEquals(rows, processUpdateResponse(separateRecordVersion, listOf(cached)))
    }

    @Test
    fun orderedSnapshotCanRefillSlotsOccupiedByRetainedHardDeletes() {
        val deleted = SimpleMarykModel.key("0ruQCs38S2QaByYof-IJgA")
        val checkpoint = 30000uL
        val header = OrderedKeysUpdate(listOf(key1), version = checkpoint)
        val removal = RemovalUpdate(deleted, checkpoint, HardDelete)
        val response = UpdatesResponse(
            dataModel = SimpleMarykModel,
            updates = listOf(header, removal),
            dataFetchType = null,
            orderedView = InitialValuesUpdate(checkpoint, initialItems),
        )

        assertEquals(initialItems, processUpdateResponse(response, emptyList()))
        for (invalidTail in listOf(initialItems.first(), initialItems.last().copy(key = deleted))) {
            assertFailsWith<IllegalArgumentException> {
                processUpdateResponse(
                    UpdatesResponse(SimpleMarykModel, response.updates, null,
                        orderedView = InitialValuesUpdate(checkpoint, listOf(initialItems.first(), invalidTail))),
                    emptyList(),
                )
            }
        }
        for (invalid in listOf(
            listOf(header),
            listOf(header.copy(keys = listOf(key2)), removal),
            listOf(header.copy(version = checkpoint - 1uL), removal),
            listOf(header.copy(keys = emptyList()), removal, removal),
        )) {
            assertFailsWith<IllegalArgumentException> {
                processUpdateResponse(response.copy(updates = invalid), emptyList())
            }
        }
    }

    @Test
    fun testInitialValues() {
        val initialValuesUpdate = InitialValuesUpdate(
            version = 123456uL,
            values = listOf(
                ValuesWithMetaData(
                    key = key1,
                    firstVersion = 123456uL,
                    lastVersion = 1234568uL,
                    isDeleted = false,
                    values = SimpleMarykModel.create {
                        value with "test value 1"
                    }
                )
            )
        )

        val newItems = processUpdateResponse(initialValuesUpdate, initialItems)

        assertEquals(1, newItems.size)

        newItems[0].apply {
            assertEquals(initialValuesUpdate.values[0], this)
        }
    }

    @Test
    fun testInitialChanges() {
        val initialChangesUpdate = InitialChangesUpdate(
            version = 123456uL,
            changes = listOf(
                DataObjectVersionedChange(
                    key = key1,
                    changes = listOf()
                )
            )
        )

        assertFailsWith<Exception> {
            processUpdateResponse(initialChangesUpdate, initialItems)
        }
    }

    @Test
    fun testAddition() {
        val addition = AdditionUpdate(
            key = SimpleMarykModel.key("0ruQCs38S2QaByYof-IJgA"),
            firstVersion = 3456uL,
            version = 4567uL,
            insertionIndex = 1,
            values = SimpleMarykModel.create {
                value with "v3"
            },
            isDeleted = false
        )

        val newItems = processUpdateResponse(addition, initialItems)

        assertEquals(3, newItems.size)

        newItems[1].apply {
            assertEquals(addition.key, key)
            assertEquals(addition.values, values)
            assertEquals(addition.firstVersion, firstVersion)
            assertEquals(addition.version, lastVersion)
            assertEquals(false, isDeleted)
        }
    }

    @Test
    fun testAdditionPreservesDeletionState() {
        val addition = AdditionUpdate(
            key = SimpleMarykModel.key("0ruQCs38S2QaByYof-IJgA"),
            firstVersion = 3456uL,
            version = 4567uL,
            insertionIndex = 1,
            values = SimpleMarykModel.create {
                value with "v3"
            },
            isDeleted = true
        )

        val newItems = processUpdateResponse(addition, initialItems)

        assertEquals(true, newItems[1].isDeleted)
    }

    @Test
    fun testChangeInPlace() {
        val newValue = "new value"

        val change = ChangeUpdate(
            key = key2,
            version = 4567uL,
            index = 1,
            changes = listOf(
                Change(
                    SimpleMarykModel.ref { value } with newValue
                )
            )
        )

        val newItems = processUpdateResponse(change, initialItems)

        assertEquals(2, newItems.size)

        newItems[1].apply {
            assertEquals(key2, key)
            assertEquals(newValue, values { value })
        }
    }

    @Test
    fun testChangeInPlacePreservesDeletionStateForNonSoftDeleteChange() {
        val deletedItems = initialItems.map {
            if (it.key == key2) it.copy(isDeleted = true) else it
        }
        val change = ChangeUpdate(
            key = key2,
            version = 4567uL,
            index = 1,
            changes = listOf(
                Change(
                    SimpleMarykModel.ref { value } with "new value"
                )
            )
        )

        val newItems = processUpdateResponse(change, deletedItems)

        assertEquals(true, newItems[1].isDeleted)
    }

    @Test
    fun testChangeInPlaceUsesLastSoftDeleteChange() {
        val change = ChangeUpdate(
            key = key2,
            version = 4567uL,
            index = 1,
            changes = listOf(
                ObjectSoftDeleteChange(true),
                Change(
                    SimpleMarykModel.ref { value } with "new value"
                ),
                ObjectSoftDeleteChange(false)
            )
        )

        val newItems = processUpdateResponse(change, initialItems)

        assertEquals(false, newItems[1].isDeleted)
    }

    @Test
    fun testChangeWithMove() {
        val newValue = "new value"

        val change = ChangeUpdate(
            key = key2,
            version = 4567uL,
            index = 0,
            changes = listOf(
                Change(
                    SimpleMarykModel.ref { value } with newValue
                )
            )
        )

        val newItems = processUpdateResponse(change, initialItems)

        assertEquals(2, newItems.size)

        newItems[0].apply {
            assertEquals(key2, key)
            assertEquals(newValue, values { value })
        }
    }

    @Test
    fun testChangeWithMovePreservesDeletionStateForNonSoftDeleteChange() {
        val deletedItems = initialItems.map {
            if (it.key == key2) it.copy(isDeleted = true) else it
        }
        val change = ChangeUpdate(
            key = key2,
            version = 4567uL,
            index = 0,
            changes = listOf(
                Change(
                    SimpleMarykModel.ref { value } with "new value"
                )
            )
        )

        val newItems = processUpdateResponse(change, deletedItems)

        assertEquals(true, newItems[0].isDeleted)
    }

    @Test
    fun testChangeWithMoveUsesLastSoftDeleteChange() {
        val change = ChangeUpdate(
            key = key2,
            version = 4567uL,
            index = 0,
            changes = listOf(
                ObjectSoftDeleteChange(false),
                ObjectSoftDeleteChange(true)
            )
        )

        val newItems = processUpdateResponse(change, initialItems)

        assertEquals(true, newItems[0].isDeleted)
    }

    @Test
    fun testRemoval() {
        val removal = RemovalUpdate(
            key = key1,
            version = 4567uL,
            reason = HardDelete
        )

        val newItems = processUpdateResponse(removal, initialItems)

        assertEquals(1, newItems.size)

        assertEquals(key2, newItems[0].key)
    }

    @Test
    fun anOldHardDeletePreservesTheNewLifetime() {
        assertPreviousLifetimeEventIsIgnored(RemovalUpdate(key1, version = 5000uL, reason = HardDelete))
    }

    @Test
    fun anOldSoftDeletePreservesTheNewLifetime() {
        assertPreviousLifetimeEventIsIgnored(RemovalUpdate(key1, version = 5000uL, reason = SoftDelete))
    }

    @Test
    fun anOldChangeCannotEditOrMoveTheNewLifetime() {
        val change = ChangeUpdate(
            key1, version = 5000uL, index = 0,
            changes = listOf(Change(SimpleMarykModel.ref { value } with "old edit"), ObjectSoftDeleteChange(true)),
        )
        assertPreviousLifetimeEventIsIgnored(change)
        assertPreviousLifetimeEventIsIgnored(change.copy(index = 5))
    }

    @Test
    fun anOldAdditionCannotReplaceTheNewLifetime() {
        assertPreviousLifetimeEventIsIgnored(AdditionUpdate(
            key = key1, firstVersion = 4000uL, version = 8000uL, insertionIndex = 5,
            isDeleted = false, values = SimpleMarykModel.create { value with "old incarnation" },
            recordVersion = 5000uL,
        ))
    }

    @Test
    fun membershipRemovalUsesTheQueryCheckpoint() {
        val removal = RemovalUpdate(key1, version = 10uL, reason = NotInRange)
        assertEquals(initialItems.drop(1), processUpdateResponse(removal, initialItems))
    }

    private fun assertPreviousLifetimeEventIsIgnored(event: IsUpdateResponse<SimpleMarykModel>) {
        val replacement = initialItems.first().copy(firstVersion = 6000uL, lastVersion = 7000uL)
        val repeated = listOf(replacement, initialItems.last(), replacement)
        assertEquals(repeated, processUpdateResponse(event, repeated))

        val response = UpdatesResponse(SimpleMarykModel, listOf(
            OrderedKeysUpdate(repeated.map { it.key }, version = maxOf(event.version, repeated.maxOf { it.lastVersion })),
            event,
        ))
        assertEquals(repeated, processUpdateResponse(response, repeated))
    }
}
