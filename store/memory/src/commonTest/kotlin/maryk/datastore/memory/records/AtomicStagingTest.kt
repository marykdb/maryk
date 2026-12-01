package maryk.datastore.memory.records

import maryk.core.clock.HLC
import maryk.core.models.key
import maryk.core.properties.types.Bytes
import maryk.datastore.memory.processors.resolveRecordForValue
import maryk.datastore.memory.records.index.UniqueIndexValues
import maryk.datastore.shared.MAX_ATOMIC_STAGED_NODES
import maryk.datastore.shared.rejectAtomicLimit
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AtomicStagingTest {
    private val reference = SimpleMarykModel.value.ref().toStorageByteArray()
    private fun record(value: String, historySize: Int = 0): DataRecord<SimpleMarykModel> {
        val key = SimpleMarykModel.key(SimpleMarykModel.create { this.value with value })
        val node = if (historySize == 0) DataRecordValue(reference, value, HLC(1uL)) else
            DataRecordHistoricValues(reference, List(historySize) { DataRecordValue(reference, value, HLC(it.toULong() + 1u)) })
        return DataRecord(key, listOf(node), HLC(1uL), HLC(1uL))
    }
    @Suppress("UNCHECKED_CAST")
    private fun index(store: DataStore<SimpleMarykModel>) = store.getOrCreateUniqueIndex(reference) as UniqueIndexValues<SimpleMarykModel, String>
    private fun budget(): (Int) -> Unit {
        var nodes = 0L
        return { count ->
            nodes += count
            if (nodes > MAX_ATOMIC_STAGED_NODES) rejectAtomicLimit("stagedNodes", MAX_ATOMIC_STAGED_NODES.toULong(), nodes.toULong())
        }
    }

    @Test
    fun smallChangeCanStageBesideLargeUntouchedHistory() {
        val store = DataStore<SimpleMarykModel>(true, true)
        val target = record("haha-target", 2)
        val unrelated = record("haha-unrelated", 100_001)
        store.records.addAll(listOf(target, unrelated).sortedBy { Bytes(it.key.bytes) })
        val index = index(store)
        index.addToIndex(target, "target", HLC(1uL))
        val staged = store.copyForAtomic(setOf(Bytes(target.key.bytes)), budget())
        val changed = staged.getByKey(target.key.bytes)!!
        assertNotSame(target, changed)
        assertSame(unrelated, staged.getByKey(unrelated.key.bytes))
        assertSame(changed, index(staged).resolveRecordForValue("target", null, false, staged))
        @Suppress("UNCHECKED_CAST")
        val history = changed.values.single() as DataRecordHistoricValues<String>
        history.add(DataRecordValue(reference, "haha-changed", HLC(3uL)))
        history.commit()
        assertEquals(2, (target.values.single() as DataRecordHistoricValues<*>).history.size)
        assertEquals(3, history.history.size)
    }

    @Test
    fun stagingChargesForChangedPostingsWithoutCopyingAnEntireIndex() {
        val store = DataStore<SimpleMarykModel>(true, false)
        val target = record("haha-target")
        store.records += target
        val original = index(store)
        repeat(2048) { original.addToIndex(target, "regular-$it", HLC(1uL)) }
        var changedNodes = 0
        val staged = store.copyForAtomic(setOf(target.key)) { changedNodes += it }
        val next = index(staged)
        val stagedRecord = checkNotNull(staged.getByKey(target.key))
        assertTrue(next.removeFromIndex(stagedRecord, "regular-512", HLC(2uL), true))
        assertNull(next["regular-512"])
        assertSame(target.indexOwner, original["regular-512"])
        assertSame(stagedRecord, next.resolveRecordForValue("regular-1536", null, false, staged))
        assertEquals(3, changedNodes)
    }

    @Test
    fun restoringACreationVersionKeepsTheSameIndexOwner() {
        val store = DataStore<SimpleMarykModel>(false, false)
        val target = record("haha-target").also { it.firstVersion = HLC(5uL) }
        store.records += target
        val index = index(store)
        assertTrue(index.addToIndex(target, "restored", HLC(5uL)))
        target.firstVersion = HLC(1uL)
        assertSame(target, index.resolveRecordForValue("restored", null, false, store))
        assertTrue(index.removeFromIndex(target, "restored", HLC(6uL), false))
    }

    @Test
    fun targetedLargeHistorySharesItsRevisionsWithoutMutatingOriginal() {
        val store = DataStore<SimpleMarykModel>(true, false)
        val target = record("haha-target", 100_001)
        store.records += target
        val staged = store.copyForAtomic(setOf(Bytes(target.key.bytes)), budget())
        val originalHistory = target.values.single() as DataRecordHistoricValues<*>
        val stagedRecord = staged.records.single()
        @Suppress("UNCHECKED_CAST")
        val stagedHistory = stagedRecord.values.single() as DataRecordHistoricValues<String>
        assertSame(originalHistory.history, stagedHistory.history)
        stagedHistory.add(DataRecordValue(reference, "haha-next", HLC(100_002uL)))
        stagedHistory.commit()
        assertEquals(100_001, originalHistory.history.size)
        assertEquals(100_002, stagedHistory.history.size)
        assertSame(target, store.records.single())
    }

    @Test
    fun claimingAnUnownedHistoricalIndexNeverChangesOriginalAndDetachesAfterCommit() {
        val store = DataStore<SimpleMarykModel>(true, false)
        val target = record("haha-target")
        val old = record("haha-old")
        store.records.addAll(listOf(target, old).sortedBy { Bytes(it.key.bytes) })
        val index = index(store)
        index.addToIndex(old, "free", HLC(1uL))
        index.removeFromIndex(old, "free", HLC(2uL), true)
        var finished = false
        val staged = store.copyForAtomic(setOf(Bytes(target.key.bytes))) { check(!finished) }
        val stagedIndex = index(staged)
        val changed = staged.getByKey(target.key.bytes)!!
        stagedIndex.addToIndex(changed, "free", HLC(3uL))
        assertNull(index["free"])
        assertSame(old, index.resolveRecordForValue("free", HLC(1uL), false, store))
        staged.finishAtomicCopy()
        finished = true
        stagedIndex.removeFromIndex(changed, "free", HLC(4uL), true)
        assertNull(stagedIndex["free"])
        assertSame(changed, stagedIndex.resolveRecordForValue("free", HLC(3uL), false, staged))
        assertNull(index["free"])
    }
}
