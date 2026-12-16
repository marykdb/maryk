package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.datastore.shared.AtomicAbort
import maryk.datastore.shared.MAX_ATOMIC_WORK_BYTES
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AtomicStagingTest {
    @Test
    fun stagedBatchReadsOnlyUnchangedKeysAndKeepsPositions() = runTest {
        val rows = RowsByteStore(0)
        val batches = mutableListOf<List<Int>>()
        val native = object : IndexedDbByteStore by rows, IndexedDbBatchReadStore {
            override suspend fun getBatchValues(storeName: String, keys: List<ByteArray>): List<ByteArray?> {
                assertEquals("rows", storeName)
                batches += keys.map(::number)
                return keys.map { if (number(it) == 3) null else it }
            }
        }
        val staged = StagedIndexedDbByteStore(native)
        staged.put("rows", key(1), key(9))
        staged.delete("rows", key(2))
        staged.put("other", key(4), key(5))
        val input = List(600) { 1 + it % 4 }
        val actual = staged.getBatch("rows", input.map(::key))
        assertEquals(0, rows.pointReads)
        assertEquals(input.chunked(256).map { batch -> batch.filter { it > 2 } }, batches)
        val expected = input.map {
            when (it) {
                1 -> 9
                4 -> 4
                else -> null
            }
        }
        assertEquals(expected, actual.map { it?.let(::number) })
        val pending = staged.getBatch("rows", listOf(key(2), key(1)))
        assertEquals(listOf(null, 9), pending.map { it?.let(::number) })
        assertEquals(3, batches.size)
    }

    @Test
    fun stagedBatchChargesEachStoredValueIncludingDuplicates() = runTest {
        installIndexedDbForTests()
        val name = "staged-budget-${Random.nextInt()}"
        val native = openIndexedDbByteStore(name, setOf("rows"))
        try {
            val rowBytes = 64 * 1024
            val key = key(1)
            native.put("rows", key, ByteArray(rowBytes - key.size))
            val repeated = List(MAX_ATOMIC_WORK_BYTES / rowBytes) { key }
            val staged = StagedIndexedDbByteStore(native)
            val bytes = assertFailsWith<AtomicAbort> { staged.getBatch("rows", repeated + listOf(key, key)) }
            assertEquals("workBytes", bytes.response.failure?.limit)
            assertEquals((MAX_ATOMIC_WORK_BYTES + rowBytes).toULong(), bytes.response.failure?.actual)

            // Aborting a native batch must leave the connection usable.
            val next = StagedIndexedDbByteStore(native)
            assertEquals(repeated.size, next.getBatch("rows", repeated).size)
        } finally {
            native.close()
            deleteTestDatabase(name)
        }
    }

    @Test
    fun unrelatedStagedRowsKeepTheNativeAddProbeAvailable() = runTest {
        var probes = 0
        val native = object : IndexedDbByteStore by RowsByteStore(0), IndexedDbAddTargetReadStore {
            override suspend fun get(storeName: String, key: ByteArray): ByteArray? = null
            override suspend fun readAddTarget(
                directory: String, tombstones: String, primary: List<String>, key: ByteArray,
                start: ByteArray, end: ByteArray?,
            ): IndexedDbAddTarget {
                probes++
                return IndexedDbAddTarget(null, null, false)
            }
        }
        val staged = StagedIndexedDbByteStore(native)
        suspend fun read(n: Int) = staged.readAddTarget(
            "directory", "tombstones", listOf("rows", "history"), key(n), key(n), key(n + 1),
        )
        staged.put("history", key(0) + 1, byteArrayOf(1))
        for (i in 1..1000) {
            assertFalse(read(i).hasPrimaryRows)
            staged.put("directory", key(i), byteArrayOf(2))
            staged.put("rows", key(i) + 1, byteArrayOf(3))
        }
        assertEquals(1000, probes)
        assertTrue(read(0).hasPrimaryRows)
        assertContentEquals(byteArrayOf(2), read(1).record)
        staged.put("tombstones", key(1001), byteArrayOf(4))
        assertContentEquals(byteArrayOf(4), read(1001).tombstone)
        staged.put("rows", key(1002) + 1, byteArrayOf(5))
        assertTrue(read(1002).hasPrimaryRows)
        staged.delete("rows", key(1002) + 1)
        assertFalse(read(1002).hasPrimaryRows)

        // A shorter key can fall between a prefix ending in ff and its next fixed-width bound.
        staged.put("rows", byteArrayOf(0, 0, 5), byteArrayOf(6))
        assertTrue(read(1279).hasPrimaryRows)
        assertEquals(1000, probes)
    }

    @Test
    fun pairedPointReadHonorsStagedWritesAndDeletes() = runTest {
        val native = RowsByteStore(0)
        val staged = StagedIndexedDbByteStore(native)
        staged.put("records", key(1), byteArrayOf())
        staged.delete("tombstones", key(2))

        val (record, tombstone) = staged.getPair("records", key(1), "tombstones", key(2))
        assertContentEquals(byteArrayOf(), record)
        assertNull(tombstone)
        assertEquals(0, native.pointReads)

        val (storedRecord, deletedTombstone) = staged.getPair("records", key(3), "tombstones", key(2))
        assertContentEquals(byteArrayOf(1), storedRecord)
        assertNull(deletedTombstone)
        assertEquals(1, native.pointReads)
    }

    @Test
    fun smallScanDoesNotLoadOrRejectALargeRange() = runTest {
        val native = RowsByteStore(100_001)
        val staged = StagedIndexedDbByteStore(native)
        assertEquals(listOf(1), staged.scan("rows", limit = 1u).map { number(it.first) })
        assertEquals(1, native.fetched)
        assertEquals(listOf(100_001), staged.scan("rows", reverse = true, limit = 1u).map { number(it.first) })
        assertEquals(2, native.fetched)
        val bounded = RowsByteStore(100_001)
        assertEquals(100_000, StagedIndexedDbByteStore(bounded).scan("rows", limit = 100_000u).size)
        assertEquals(100_000, bounded.fetched)
    }

    @Test
    fun smallScanBoundsPendingWritesInBothDirections() = runTest {
        val staged = StagedIndexedDbByteStore(RowsByteStore(1024))
        for (i in (1..1024).shuffled(Random(42))) {
            if (i % 2 == 0) staged.delete("rows", key(i))
            else staged.put("rows", key(i), byteArrayOf(7))
        }
        for (reverse in listOf(false, true)) {
            val expected = if (reverse) listOf(1023, 1021, 1019) else listOf(1, 3, 5)
            val prefix = staged.stagedPuts("rows", reverse, 3u) { true }
            assertEquals(expected, prefix.map { number(it.key) })
            val page = staged.scan("rows", reverse = reverse, limit = 3u)
            assertEquals(expected, page.map { number(it.first) })
            assertTrue(page.all { it.second.single() == 7.toByte() })
        }
    }

    @Test
    fun mergesAcrossPagesWithDeletesOverwritesReverseAndBounds() = runTest {
        val native = RowsByteStore(2000)
        val staged = StagedIndexedDbByteStore(native)
        for (i in 1..300) staged.delete("rows", key(i))
        staged.put("rows", key(0), byteArrayOf(5))
        staged.put("rows", key(2), byteArrayOf(6))
        staged.put("rows", key(2), byteArrayOf(7))
        staged.put("other", key(1), byteArrayOf(9))
        val forward = staged.scan("rows", limit = 10u)
        assertEquals(listOf(0, 2) + (301..308), forward.map { number(it.first) })
        assertEquals(7, staged.get("rows", key(2))!!.single().toInt())
        assertEquals(302, staged.operations.size)
        assertTrue(native.fetched <= 310)
        assertEquals(listOf(309, 308, 307, 306, 305), staged.scan("rows", key(304), false, key(310), false, true, 5u).map { number(it.first) })
        assertTrue(staged.scan("rows", limit = 0u).isEmpty())
    }

    @Test
    fun workAndScanBudgetsHaveStructuredRejections() = runTest {
        val staged = StagedIndexedDbByteStore(RowsByteStore(0))
        val bytes = assertFailsWith<AtomicAbort> { staged.put("rows", key(1), ByteArray(MAX_ATOMIC_WORK_BYTES)) }
        assertEquals("workBytes", bytes.response.failure?.limit)
        assertEquals(MAX_ATOMIC_WORK_BYTES.toULong(), bytes.response.failure?.maximum)
        assertEquals((MAX_ATOMIC_WORK_BYTES + 4).toULong(), bytes.response.failure?.actual)
        val rows = assertFailsWith<AtomicAbort> { StagedIndexedDbByteStore(RowsByteStore(100_001)).scan("rows") }
        assertEquals("scanRows", rows.response.failure?.limit)
        assertEquals(100_001uL, rows.response.failure?.actual)
    }

    private class RowsByteStore(private val rows: Int) : IndexedDbByteStore {
        var fetched = 0
        var pointReads = 0
        override suspend fun close() {}
        override suspend fun get(storeName: String, key: ByteArray): ByteArray {
            pointReads++
            return byteArrayOf(1)
        }
        override suspend fun put(storeName: String, key: ByteArray, value: ByteArray) = error("Unexpected native write")
        override suspend fun delete(storeName: String, key: ByteArray) = error("Unexpected native delete")
        override suspend fun scan(storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?, includeEnd: Boolean, reverse: Boolean, limit: UInt): List<Pair<ByteArray, ByteArray>> {
            check(limit <= 256u)
            val first = maxOf(1, startKey?.let { number(it) + if (includeStart) 0 else 1 } ?: 1)
            val last = minOf(rows, endKey?.let { number(it) - if (includeEnd) 0 else 1 } ?: rows)
            val range = if (reverse) last downTo first else first..last
            val result = range.asSequence().take(limit.toInt()).map { key(it) to byteArrayOf(1) }.toList()
            fetched += result.size
            return result
        }
    }
    companion object {
        private fun key(value: Int) = ByteArray(4) { i -> (value ushr (24 - i * 8)).toByte() }
        private fun number(key: ByteArray) = key.fold(0) { value, byte -> (value shl 8) or (byte.toInt() and 255) }
    }
}
