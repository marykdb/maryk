package maryk.datastore.indexeddb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import maryk.lib.bytes.combineToByteArray
import maryk.core.properties.types.Bytes
import maryk.lib.extensions.compare.matchesRangePart
import maryk.datastore.indexeddb.processors.createChangeLogRowKey
import maryk.datastore.indexeddb.processors.createHistoricVersionedRowKey
import maryk.datastore.indexeddb.processors.readHistoricUniqueKey
import maryk.datastore.indexeddb.processors.scanChangeLogRows
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndexedDbByteStoreTest {
    @Test
    fun reopenedWidthsRequireMatchingDatabaseDirectoryAndCommittedRevision() {
        val name = "widths-${Random.nextInt()}"
        val writer = IndexedDbPageSizes(name)
        val plan = requireNotNull(writer.plan(listOf(
            IndexedDbWriteOperation.Put("k:1", byteArrayOf(1), byteArrayOf(2, 3)),
            IndexedDbWriteOperation.Put("meta", TransactionRevisionKey, ByteArray(16) { 1 }),
        )))
        fun reopened(database: String = name, store: String = "k:1", revision: Bytes? = plan.next): Int {
            val reader = IndexedDbPageSizes(database)
            return reader.count(requireNotNull(reader.window(store, null, true, null, true, false, 8u, 10)), revision)
        }
        assertEquals(0, reopened())
        writer.committed(plan, empty = true, prior = null)
        assertEquals(4, reopened())
        assertEquals(0, reopened(database = "$name-other"))
        assertEquals(0, reopened(store = "k:2"))
        assertEquals(0, reopened(revision = null))
        assertEquals(0, reopened(revision = Bytes(ByteArray(16) { 2 })))

        // A measured page is specific to its connection, even with the same revision.
        val window = requireNotNull(writer.window("k:2", null, true, null, true, false, 8u, 10))
        writer.count(window, plan.next)
        writer.remember(window, plan.next, List(2) { byteArrayOf(it.toByte()) to byteArrayOf(1) })
        assertEquals(3, writer.count(window, plan.next))
        assertEquals(0, reopened(store = "k:2"))
        repeat(64) { IndexedDbPageSizes("$name-$it").committed(plan, empty = true, prior = null) }
        assertEquals(0, reopened())
    }

    @Test
    fun writtenWidthsRequireAnEmptyDirectoryAndUnbrokenRevisions() {
        val sizes = IndexedDbPageSizes()
        fun revision(number: Int) = ByteArray(16) { number.toByte() }
        fun plan(number: Int, size: Int) = sizes.plan(listOf(
            IndexedDbWriteOperation.Put("k:1", byteArrayOf(number.toByte()), ByteArray(size)),
            IndexedDbWriteOperation.Put("meta", TransactionRevisionKey, revision(number)),
        ))
        fun count(number: Int, limit: UInt = 8u) = sizes.count(
            requireNotNull(sizes.window("k:1", null, true, null, true, false, limit, 10)), Bytes(revision(number)),
        )
        val first = requireNotNull(plan(1, 2))
        assertEquals(0, count(1))
        sizes.committed(first, empty = true, prior = null)
        assertEquals(4, count(1))
        assertEquals(0, count(2))
        sizes.committed(requireNotNull(plan(2, 4)), empty = false, prior = first.next)
        // Two larger rows could cross the limit, but two shorter ones might not.
        assertEquals(0, count(2))
        assertEquals(2, count(2, limit = 2u))
        sizes.committed(requireNotNull(plan(4, 2)), empty = false, prior = Bytes(revision(3)))
        assertEquals(0, count(4, limit = 2u))
        assertNull(plan(5, 2))

        val reopened = IndexedDbPageSizes()
        reopened.committed(first, empty = false, prior = null)
        assertEquals(0, reopened.count(
            requireNotNull(reopened.window("k:1", null, true, null, true, false, 8u, 10)), first.next,
        ))
    }

    @Test
    fun measuredDirectoryPageRechecksRevisionBeforeBulkRead() = runTest {
        installIndexedDbForTests()
        val database = "maryk-page-revision-${Random.nextInt()}"
        val stores = setOf("meta", "k:1")
        val reader = openIndexedDbByteStore(database, stores)
        val peer = openIndexedDbByteStore(database, stores)
        try {
            val writer = AtomicAwareIndexedDbByteStore(peer, Any())
            writer.writeBatch((0..7).map {
                IndexedDbWriteOperation.Put("k:1", byteArrayOf(it.toByte()), byteArrayOf(42))
            })
            suspend fun read(reverse: Boolean = false) =
                reader.readPage("k:1", null, true, null, true, reverse, 8u, 8).map { it.first.single().toInt() }
            repeat(2) {
                assertEquals((0..3).toList(), read())
                assertEquals((7 downTo 4).toList(), read(true))
            }
            suspend fun tail() = reader.readPage("k:1", byteArrayOf(5), true, null, true, false, 8u, 8)
                .map { it.first.single().toInt() }
            repeat(2) { assertEquals(listOf(5, 6, 7), tail()) }
            writer.put("k:1", byteArrayOf(8), byteArrayOf(42))
            assertEquals(listOf(5, 6, 7, 8), tail())
            writer.put("k:1", byteArrayOf(0), ByteArray(20))
            assertEquals(listOf(0), read())
            writer.put("k:1", byteArrayOf(0), byteArrayOf(42))
            assertEquals((0..3).toList(), read())
        } finally {
            peer.close()
            reader.close()
        }
    }

    @Test
    fun byteLimitedPagesResumeAfterExactAndOversizedRows() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("maryk-indexeddb-page-${Random.nextInt()}", setOf("rows"))
        try {
            for ((index, size) in listOf(1, 1, 9, 1, 1).withIndex()) {
                store.put("rows", byteArrayOf(index.toByte()), ByteArray(size))
            }
            val staged = StagedIndexedDbByteStore(store)
            staged.delete("rows", byteArrayOf(1))
            staged.put("rows", byteArrayOf(3), ByteArray(7))
            for (reverse in listOf(false, true)) {
                val expected = if (reverse) (4 downTo 0).toList() else (0..4).toList()
                assertEquals(expected, store.scan("rows", reverse = reverse, limit = 5u).map { it.first.single().toInt() })
                val reader = AtomicAwareIndexedDbByteStore(store, Any())
                val pages = mutableListOf<Int>()
                reader.onReadBatch = { _, count -> pages += count }
                val seen = mutableListOf<Int>()
                reader.scanInBatches("rows", reverse = reverse, targetLimit = 5u, byteLimit = 4) { key, _ ->
                    seen += key.single().toInt()
                    true
                }
                assertEquals(expected, seen)
                assertEquals(listOf(2, 1, 2), pages)

                seen.clear()
                staged.scanInBatches("rows", reverse = reverse, targetLimit = UInt.MAX_VALUE, byteLimit = 4) { key, value ->
                    seen += key.single().toInt()
                    if (key.single().toInt() == 3) assertEquals(7, value.size)
                    true
                }
                assertEquals(expected - 1, seen)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun probesExactKeysAndExclusiveRangesAcrossStores() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("maryk-indexeddb-probes-${Random.nextInt()}", setOf("first", "second"))
        try {
            val prefix = byteArrayOf(1)
            val upperBound = byteArrayOf(2)
            val exact = IndexedDbKeyProbe(prefix, exact = true)
            val range = IndexedDbKeyProbe(prefix, upperBound)
            val probes = listOf(exact, range, IndexedDbKeyProbe(upperBound, exact = true), range)
            store.put("second", upperBound, byteArrayOf())
            assertContentEquals(booleanArrayOf(false, false, true, false), store.probeKeys(listOf("first", "second"), probes))
            store.put("first", byteArrayOf(1, 0), byteArrayOf())
            assertContentEquals(booleanArrayOf(false, true, true, true), store.probeKeys(listOf("first", "second"), probes))
        } finally {
            store.close()
        }
    }

    @Test
    fun pairedPointReadPreservesPositionsAndEmptyValues() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("maryk-indexeddb-pair-${Random.nextInt()}", setOf("first", "second"))
        val firstKey = byteArrayOf(1)
        val secondKey = byteArrayOf(2)
        try {
            store.put("first", firstKey, byteArrayOf())
            store.put("second", secondKey, byteArrayOf(3))

            val (first, second) = store.getPair("first", firstKey, "second", secondKey)
            assertContentEquals(byteArrayOf(), first)
            assertContentEquals(byteArrayOf(3), second)

            val (missing, present) = store.getPair("second", firstKey, "first", firstKey)
            assertNull(missing)
            assertContentEquals(byteArrayOf(), present)
        } finally {
            store.close()
        }
    }

    @Test
    fun roundTripsValuesAndScansInOrder() = runTest {
        installIndexedDbForTests()

        val store = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-byte-store-test",
            objectStoreNames = setOf("scan")
        )

        try {
            store.put("scan", byteArrayOf(1), byteArrayOf(10))
            store.put("scan", byteArrayOf(2), byteArrayOf(20))
            store.put("scan", byteArrayOf(3), byteArrayOf(30))

            assertContentEquals(byteArrayOf(20), store.get("scan", byteArrayOf(2)))

            val ascending = store.scan("scan")
            assertEquals(listOf(1, 2, 3), ascending.map { (key, _) -> key.single().toInt() })

            val descending = store.scan("scan", reverse = true)
            assertEquals(listOf(3, 2, 1), descending.map { (key, _) -> key.single().toInt() })
            val limitedDescending = store.scan("scan", endKey = byteArrayOf(3), includeEnd = false, reverse = true, limit = 2u)
            assertEquals(listOf(2 to 20, 1 to 10), limitedDescending.map { (key, value) ->
                key.single().toInt() to value.single().toInt()
            })

            val bounded = store.scan(
                "scan",
                startKey = byteArrayOf(2),
                includeStart = false,
                endKey = byteArrayOf(3),
                includeEnd = true
            )
            assertEquals(listOf(3), bounded.map { (key, _) -> key.single().toInt() })

            store.delete("scan", byteArrayOf(2))
            assertNull(store.get("scan", byteArrayOf(2)))
        } finally {
            store.close()
        }
    }

    @Test
    fun nativeAddTargetReadsRespectPendingPrimaryRowsAndTombstoneChanges() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("maryk-staged-add-target-${Random.nextInt()}", setOf("directory", "deletions", "rows"))
        try {
            val key = byteArrayOf(1)
            val end = byteArrayOf(2)
            val row = byteArrayOf(1, 0)
            store.put("deletions", key, byteArrayOf(20))
            store.put("rows", row, byteArrayOf(30))
            val staged = StagedIndexedDbByteStore(store)
            suspend fun read() = staged.readAddTarget("directory", "deletions", listOf("rows"), key, key, end)

            val native = read()
            assertNull(native.record)
            assertContentEquals(byteArrayOf(20), native.tombstone)
            assertTrue(native.hasPrimaryRows)

            staged.delete("deletions", key)
            staged.delete("rows", row)
            val deleted = read()
            assertNull(deleted.tombstone)
            assertFalse(deleted.hasPrimaryRows)

            staged.put("rows", byteArrayOf(1, 1), byteArrayOf(40))
            assertTrue(read().hasPrimaryRows)
            staged.put("directory", key, byteArrayOf(50))
            assertContentEquals(byteArrayOf(50), read().record)
        } finally {
            store.close()
        }
    }

    @Test
    fun scansUnsignedByteKeysAndEmptyRanges() = runTest {
        installIndexedDbForTests()

        val store = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-byte-order-test",
            objectStoreNames = setOf("scan")
        )

        try {
            val keys = listOf(
                byteArrayOf(0x00),
                byteArrayOf(0x7f),
                byteArrayOf(0x80.toByte()),
                byteArrayOf(0xff.toByte()),
            )
            keys.forEachIndexed { index, key ->
                store.put("scan", key, byteArrayOf(index.toByte()))
            }

            assertEquals(
                listOf(0x00, 0x7f, 0x80, 0xff),
                store.scan("scan").map { (key, _) -> key.single().toInt() and 0xff }
            )
            assertEquals(
                listOf(0xff, 0x80, 0x7f, 0x00),
                store.scan("scan", reverse = true).map { (key, _) -> key.single().toInt() and 0xff }
            )

            assertTrue {
                store.scan(
                    "scan",
                    startKey = byteArrayOf(0x80.toByte()),
                    endKey = byteArrayOf(0x80.toByte()),
                    includeStart = false,
                    includeEnd = true,
                ).isEmpty()
            }
            assertTrue {
                store.scan(
                    "scan",
                    startKey = byteArrayOf(0xff.toByte()),
                    endKey = byteArrayOf(0x7f),
                ).isEmpty()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun objectScopedPrefixesDoNotCollide() = runTest {
        installIndexedDbForTests()

        val store = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-object-prefix-test",
            objectStoreNames = setOf("rows")
        )

        val key = byteArrayOf(1)
        val keyWithSameRawPrefix = byteArrayOf(1, 2)
        val prefix = createObjectRowKeyPrefix(key)
        val siblingPrefix = createObjectRowKeyPrefix(keyWithSameRawPrefix)

        try {
            store.put("rows", combineToByteArray(prefix, byteArrayOf(1)), byteArrayOf(10))
            store.put("rows", combineToByteArray(siblingPrefix, byteArrayOf(1)), byteArrayOf(20))

            val rows = store.scan(
                storeName = "rows",
                startKey = prefix,
                endKey = prefix.nextPrefixUpperBound(),
                includeEnd = false,
            ).filter { (rowKey, _) ->
                rowKey.matchesRangePart(0, prefix, sourceLength = rowKey.size, length = prefix.size)
            }

            assertEquals(1, rows.size)
            assertContentEquals(byteArrayOf(10), rows.single().second)
        } finally {
            store.close()
        }
    }

    @Test
    fun writeBatchFailsWithoutPartialWrites() = runTest {
        installIndexedDbForTests()

        val store = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-byte-batch-atomic-test",
            objectStoreNames = setOf("rows")
        )

        try {
            store.writeBatch(
                listOf(
                    IndexedDbWriteOperation.Put("rows", byteArrayOf(1), byteArrayOf(10)),
                    IndexedDbWriteOperation.Put("rows", byteArrayOf(2), byteArrayOf(20)),
                )
            )

            assertContentEquals(byteArrayOf(10), store.get("rows", byteArrayOf(1)))
            assertContentEquals(byteArrayOf(20), store.get("rows", byteArrayOf(2)))

            assertFailsWith<Throwable> {
                store.writeBatch(
                    listOf(
                        IndexedDbWriteOperation.Put("rows", byteArrayOf(3), byteArrayOf(30)),
                        IndexedDbWriteOperation.Put("missing", byteArrayOf(4), byteArrayOf(40)),
                    )
                )
            }

            assertNull(store.get("rows", byteArrayOf(3)))
            assertContentEquals(byteArrayOf(10), store.get("rows", byteArrayOf(1)))
            assertContentEquals(byteArrayOf(20), store.get("rows", byteArrayOf(2)))
        } finally {
            store.close()
        }
    }

    @Test
    fun opensExistingDatabaseWithAdditionalObjectStores() = runTest {
        installIndexedDbForTests()

        val databaseName = "maryk-indexeddb-byte-schema-upgrade-test-${Random.nextInt()}"
        val initial = openIndexedDbByteStore(
            databaseName = databaseName,
            objectStoreNames = setOf("first")
        )

        try {
            initial.put("first", byteArrayOf(1), byteArrayOf(10))
        } finally {
            initial.close()
        }

        val upgraded = openIndexedDbByteStore(
            databaseName = databaseName,
            objectStoreNames = setOf("first", "second")
        )

        try {
            assertContentEquals(byteArrayOf(10), upgraded.get("first", byteArrayOf(1)))
            upgraded.put("second", byteArrayOf(2), byteArrayOf(20))
            assertContentEquals(byteArrayOf(20), upgraded.get("second", byteArrayOf(2)))
        } finally {
            upgraded.close()
        }

        val reopened = openIndexedDbByteStore(
            databaseName = databaseName,
            objectStoreNames = setOf("first", "second")
        )

        try {
            assertContentEquals(byteArrayOf(20), reopened.get("second", byteArrayOf(2)))
        } finally {
            reopened.close()
        }
    }

    @Test
    fun explicitVersionDoesNotSilentlyUpgradeForAdditionalObjectStores() = runTest {
        installIndexedDbForTests()

        val databaseName = "maryk-indexeddb-explicit-schema-version-${Random.nextInt()}"
        val initial = openIndexedDbByteStore(
            databaseName = databaseName,
            objectStoreNames = setOf("first"),
            version = 2,
        )
        initial.close()

        assertFailsWith<IllegalStateException> {
            openIndexedDbByteStore(
                databaseName = databaseName,
                objectStoreNames = setOf("first", "second"),
                version = 2,
            )
        }
    }

    @Test
    fun historicUniqueLookupSkipsMalformedRowsButHonorsRelease() = runTest {
        installIndexedDbForTests()

        val databaseName = "maryk-indexeddb-historic-unique-prefix-${Random.nextInt()}"
        val store = openIndexedDbByteStore(databaseName, setOf("historic-unique"))
        val uniqueKey = byteArrayOf(1)
        val requestedVersion = 2uL
        val expectedObjectKey = byteArrayOf(10)
        try {
            store.writeBatch(
                listOf(
                    IndexedDbWriteOperation.Put(
                        "historic-unique",
                        createHistoricVersionedRowKey(uniqueKey, 1uL),
                        byteArrayOf(98, 99),
                    ),
                    IndexedDbWriteOperation.Put(
                        "historic-unique",
                        createHistoricVersionedRowKey(uniqueKey, 0uL),
                        expectedObjectKey,
                    ),
                    IndexedDbWriteOperation.Put(
                        "historic-unique",
                        createHistoricVersionedRowKey(
                            createHistoricVersionedRowKey(uniqueKey, requestedVersion),
                            0uL,
                        ),
                        byteArrayOf(99),
                    ),
                ),
            )

            assertContentEquals(
                expectedObjectKey,
                store.readHistoricUniqueKey("historic-unique", uniqueKey, requestedVersion, expectedObjectKey.size),
            )
            store.put("historic-unique", createHistoricVersionedRowKey(uniqueKey, 1uL), byteArrayOf())
            assertEquals(null, store.readHistoricUniqueKey("historic-unique", uniqueKey, requestedVersion, expectedObjectKey.size))
        } finally {
            store.close()
        }
    }

    @Test
    fun cancellingOpenClosesLateConnectionBeforeUpgrade() = runTest {
        installIndexedDbForTests()

        val databaseName = "maryk-indexeddb-cancelled-open-${Random.nextInt()}"
        val cancelledOpen = async(start = CoroutineStart.UNDISPATCHED) {
            openIndexedDbByteStore(databaseName, setOf("initial"))
        }
        cancelledOpen.cancelAndJoin()

        val upgraded = openIndexedDbByteStore(databaseName, setOf("initial", "added"))
        try {
            upgraded.put("added", byteArrayOf(1), byteArrayOf(10))
            assertContentEquals(byteArrayOf(10), upgraded.get("added", byteArrayOf(1)))
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun cancellingOpenAfterResumeClosesConnectionBeforeUpgrade() = runTest {
        installIndexedDbForTests()

        val databaseName = "maryk-indexeddb-cancelled-open-resume-${Random.nextInt()}"
        lateinit var cancelledOpen: Deferred<IndexedDbByteStore>
        setOpenResumeHookForTests { cancelledOpen.cancel() }
        try {
            cancelledOpen = async(start = CoroutineStart.LAZY) {
                openIndexedDbByteStore(databaseName, setOf("initial"))
            }
            cancelledOpen.start()
            cancelledOpen.cancelAndJoin()
        } finally {
            setOpenResumeHookForTests(null)
        }

        val upgraded = openIndexedDbByteStore(databaseName, setOf("initial", "added"))
        try {
            upgraded.put("added", byteArrayOf(1), byteArrayOf(10))
            assertContentEquals(byteArrayOf(10), upgraded.get("added", byteArrayOf(1)))
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun cancellingBulkScanAbortsItsReadonlyTransaction() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-cancelled-bulk-scan-${Random.nextInt()}",
            objectStoreNames = setOf("rows"),
        )
        try {
            store.writeBatch((0..2).map { index ->
                IndexedDbWriteOperation.Put("rows", byteArrayOf(index.toByte()), byteArrayOf(index.toByte()))
            })
            for (reverse in listOf(false, true)) {
                val scan = async(start = CoroutineStart.UNDISPATCHED) {
                    store.scan("rows", reverse = reverse, limit = 256u)
                }
                scan.cancel()
                assertFailsWith<CancellationException> { scan.await() }
            }
            assertContentEquals(byteArrayOf(2), store.get("rows", byteArrayOf(2)))
        } finally { store.close() }
    }

    @Test
    fun boundedCursorScanStopsOnTheLastRequestedRow() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("maryk-indexeddb-bounded-cursor-${Random.nextInt()}", setOf("rows"))
        try {
            store.writeBatch((1..260).map { index ->
                val key = byteArrayOf((index shr 8).toByte(), index.toByte())
                IndexedDbWriteOperation.Put("rows", key, byteArrayOf(index.toByte()))
            })

            suspend fun assertPage(reverse: Boolean, limit: UInt, expected: List<Int>) {
                val restore = installCursorContinueHookForTests {}
                val calls: Int
                val rows = try {
                    store.scan("rows", reverse = reverse, limit = limit)
                } finally {
                    calls = restore()
                }
                assertEquals(expected, rows.map { (key, _) ->
                    (key[0].toUByte().toInt() shl 8) or key[1].toUByte().toInt()
                })
                assertEquals(maxOf(0, expected.size - 1), calls)
            }

            assertPage(reverse = false, limit = 1u, expected = listOf(1))
            // Limits above a native bulk page use the cursor path on all browsers.
            assertPage(reverse = true, limit = 257u, expected = (260 downTo 4).toList())
            assertPage(reverse = true, limit = 0u, expected = emptyList())
        } finally {
            store.close()
        }
    }

    @Test
    fun cancellingScanAbortsCursorBeforeNextContinuation() = runTest {
        installIndexedDbForTests()

        val store = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-cancelled-scan-${Random.nextInt()}",
            objectStoreNames = setOf("rows"),
        )
        lateinit var scan: Deferred<List<Pair<ByteArray, ByteArray>>>
        val cursorContinueCalls = installCursorContinueHookForTests { scan.cancel() }

        try {
            repeat(3) { index ->
                store.put("rows", byteArrayOf(index.toByte()), byteArrayOf(index.toByte()))
            }

            scan = async(start = CoroutineStart.UNDISPATCHED) {
                store.scan("rows", reverse = true, limit = 257u)
            }
            assertFailsWith<CancellationException> { scan.await() }
            delay(1)
            assertEquals(1, cursorContinueCalls())
            assertContentEquals(byteArrayOf(2), store.get("rows", byteArrayOf(2)))
        } finally {
            val _ = cursorContinueCalls()
            store.close()
        }
    }

    @Test
    fun writeTransactionsSerializeAcrossStoreInstances() = runTest {
        installIndexedDbForTests()

        val first = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-byte-write-lock-test",
            objectStoreNames = setOf("rows")
        )
        val second = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-byte-write-lock-test",
            objectStoreNames = setOf("rows")
        )
        val events = mutableListOf<String>()

        try {
            val firstJob = async {
                first.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) {
                    events += "first-start"
                    delay(50)
                    events += "first-end"
                }
            }
            val secondJob = async {
                while ("first-start" !in events) {
                    delay(1)
                }
                second.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) {
                    events += "second"
                }
            }

            firstJob.await()
            secondJob.await()

            assertEquals(listOf("first-start", "first-end", "second"), events)
        } finally {
            first.close()
            second.close()
        }
    }

    @Test
    fun writeTransactionsSerializeOnTheSameStoreInstance() = runTest {
        installIndexedDbForTests()

        val store = openIndexedDbByteStore(
            databaseName = "maryk-indexeddb-byte-same-instance-write-lock-test-${Random.nextInt()}",
            objectStoreNames = setOf("rows"),
        )
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()

        try {
            val first = async {
                store.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                }
            }
            firstEntered.await()

            val second = async(start = CoroutineStart.UNDISPATCHED) {
                store.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) {
                    secondEntered.complete(Unit)
                }
            }

            assertFalse(secondEntered.isCompleted)
            releaseFirst.complete(Unit)
            first.await()
            second.await()
            assertTrue(secondEntered.isCompleted)
        } finally {
            releaseFirst.complete(Unit)
            store.close()
        }
    }

    @Test
    fun fallbackLeaseWritesAndCleansUpWithoutWebLocks() = runTest {
        installIndexedDbForTests()

        withoutWebLocks {
            val store = openIndexedDbByteStore(
                databaseName = "maryk-indexeddb-fallback-lease-test-${Random.nextInt()}",
                objectStoreNames = setOf("rows"),
            )

            try {
                store.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) { transactionStore ->
                    transactionStore.put("rows", byteArrayOf(1), byteArrayOf(10))
                }

                assertContentEquals(byteArrayOf(10), store.get("rows", byteArrayOf(1)))
                assertTrue(store.scan("__maryk_write_lease").isEmpty())
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun fallbackLeaseHandlesThrowingWebLocksGetterAndRestoresIt() = runTest {
        installIndexedDbForTests()
        val hadWebLocks = webLocksAvailableForTests()

        withThrowingWebLocks {
            val store = openIndexedDbByteStore(
                databaseName = "maryk-indexeddb-throwing-lease-test-${Random.nextInt()}",
                objectStoreNames = setOf("rows"),
            )

            try {
                store.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) { transactionStore ->
                    transactionStore.put("rows", byteArrayOf(1), byteArrayOf(10))
                }
                assertContentEquals(byteArrayOf(10), store.get("rows", byteArrayOf(1)))
                assertTrue(store.scan("__maryk_write_lease").isEmpty())
            } finally {
                store.close()
            }
        }

        assertEquals(hadWebLocks, webLocksAvailableForTests())
    }

    @Test
    fun cancellingFallbackWaitDoesNotLeaveLeaseBehind() = runTest {
        installIndexedDbForTests()

        withoutWebLocks {
            val databaseName = "maryk-indexeddb-cancelled-lease-test-${Random.nextInt()}"
            val first = openIndexedDbByteStore(databaseName, setOf("rows"))
            val second = openIndexedDbByteStore(databaseName, setOf("rows"))
            val events = mutableListOf<String>()

            try {
                val firstJob = async {
                    first.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) {
                        events += "first-start"
                        delay(1_000)
                    }
                }
                while ("first-start" !in events) delay(1)

                val cancelledJob = async {
                    second.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) { transactionStore ->
                        transactionStore.put("rows", byteArrayOf(2), byteArrayOf(20))
                    }
                }
                delay(20)
                cancelledJob.cancelAndJoin()
                firstJob.cancelAndJoin()

                second.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) { transactionStore ->
                    transactionStore.put("rows", byteArrayOf(3), byteArrayOf(30))
                }
                assertContentEquals(byteArrayOf(30), second.get("rows", byteArrayOf(3)))
                assertTrue(second.scan("__maryk_write_lease").isEmpty())
            } finally {
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun cancellingAfterFallbackAcquireReleasesLeaseBeforeHandoff() = runTest {
        installIndexedDbForTests()

        withoutWebLocks {
            val databaseName = "maryk-indexeddb-cancelled-handoff-test-${Random.nextInt()}"
            val first = openIndexedDbByteStore(databaseName, setOf("rows"))
            val second = openIndexedDbByteStore(databaseName, setOf("rows"))
            val reachedHandoff = CompletableDeferred<Unit>()
            lateinit var cancelledJob: Job

            try {
                setLeaseAcquisitionHandoffHookForTests {
                    cancelledJob.cancel()
                    reachedHandoff.complete(Unit)
                }
                cancelledJob = async(start = CoroutineStart.LAZY) {
                    second.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) { transactionStore ->
                        transactionStore.put("rows", byteArrayOf(2), byteArrayOf(20))
                    }
                }
                cancelledJob.start()
                reachedHandoff.await()
                cancelledJob.join()
                assertTrue(cancelledJob.isCancelled)
                setLeaseAcquisitionHandoffHookForTests(null)

                first.transaction(setOf("rows"), IndexedDbTransactionMode.READWRITE) { transactionStore ->
                    transactionStore.put("rows", byteArrayOf(3), byteArrayOf(30))
                }
                assertNull(first.get("rows", byteArrayOf(2)))
                assertContentEquals(byteArrayOf(30), first.get("rows", byteArrayOf(3)))
                assertTrue(first.scan("__maryk_write_lease").isEmpty())
            } finally {
                setLeaseAcquisitionHandoffHookForTests(null)
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun changeLogCursorReadsOnlyTheRequestedKeyAndVersionBounds() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("change-window-${Random.nextInt()}", setOf("rows"))
        try {
            val key = byteArrayOf(1)
            store.writeBatch(
                (0..128).map { version ->
                    IndexedDbWriteOperation.Put("rows", createChangeLogRowKey(key, version.toULong()), byteArrayOf(version.toByte()))
                } + IndexedDbWriteOperation.Put("rows", createChangeLogRowKey(byteArrayOf(2), 126uL), byteArrayOf(42)),
            )
            var scans = 0
            val observed = object : IndexedDbByteStore by store {
                override suspend fun scan(
                    storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?,
                    includeEnd: Boolean, reverse: Boolean, limit: UInt,
                ): List<Pair<ByteArray, ByteArray>> {
                    scans++
                    assertContentEquals(createChangeLogRowKey(key, 125uL), startKey)
                    assertContentEquals(createChangeLogRowKey(key, 127uL), endKey)
                    assertTrue(includeStart)
                    assertTrue(includeEnd)
                    return store.scan(storeName, startKey, includeStart, endKey, includeEnd, reverse, limit)
                }
            }
            assertEquals(listOf(125, 126, 127), observed.scanChangeLogRows("rows", key, 125uL, 127uL)
                .map { it.second.single().toInt() })
            assertTrue(observed.scanChangeLogRows("rows", key, 128uL, 127uL).isEmpty())
            assertEquals(1, scans)
        } finally {
            store.close()
        }
    }

    @Test
    fun keyRangesSkipPayloadsAndExcludeTheNextPrefixAcrossPages() = runTest {
        installIndexedDbForTests()
        val store = openIndexedDbByteStore("key-range-${Random.nextInt()}", setOf("rows"))
        try {
            fun key(i: Int) = byteArrayOf((i shr 8).toByte(), i.toByte())
            store.writeBatch((0..260).map { IndexedDbWriteOperation.Put("rows", key(it), byteArrayOf(42)) })
            val recording = RecordingScanByteStore()
            val native = object : IndexedDbByteStore by recording, IndexedDbKeyReadStore by (store as IndexedDbKeyReadStore) {}
            val fallback = object : IndexedDbByteStore by store {}
            for (reader in listOf<IndexedDbByteStore>(native, fallback)) {
                var next = 1
                reader.scanKeyRange("rows", key(1), key(259)) {
                    assertContentEquals(key(next++), it)
                    true
                }
                assertEquals(259, next)
                var visited = 0
                reader.scanKeyRange("rows") { ++visited < 3 }
                assertEquals(3, visited)
            }
            assertTrue(recording.requestedLimits.isEmpty())
            val wrapped = AtomicAwareIndexedDbByteStore(recording, Any())
            wrapped.scanKeyRange("rows") { false }
            assertEquals(listOf(16u), recording.requestedLimits)
        } finally {
            store.close()
        }
    }

    @Test
    fun lastScanPageOnlyRequestsRemainingRows() = runTest {
        for (reverse in listOf(false, true)) {
            val store = RecordingScanByteStore(rowsPerScan = 256)
            var processed = 0
            store.scanInBatches("rows", reverse = reverse, targetLimit = 258u, firstBatchSize = 1u) { _, _ ->
                processed++
                true
            }
            assertEquals(258, processed)
            assertEquals(listOf(1u, 256u, 1u), store.requestedLimits)
        }
    }

    @Test
    fun bulkMarkerReadsRequireTheWholePageToFit() = runTest {
        val budgets = mutableListOf<Int>()
        val store = object : IndexedDbByteStore by RecordingScanByteStore(), IndexedDbPageReader {
            override suspend fun scanPage(
                storeName: String, startKey: ByteArray?, includeStart: Boolean, endKey: ByteArray?,
                includeEnd: Boolean, reverse: Boolean, limit: UInt, byteLimit: Int,
            ): List<Pair<ByteArray, ByteArray>> {
                budgets += byteLimit
                return emptyList()
            }
        }
        for (reverse in listOf(false, true)) {
            for (width in listOf(2, 3, null)) {
                store.scanInBatches("hi:1", reverse = reverse, targetLimit = 4u, byteLimit = 8, fixedRowBytes = width) { _, _ -> true }
            }
        }
        assertEquals(listOf(0, 8, 8, 0, 8, 8), budgets)
    }

    @Test
    fun scanInBatchesCapsNativePageSize() = runTest {
        val store = RecordingScanByteStore()

        store.scanInBatches(
            storeName = "rows",
            targetLimit = UInt.MAX_VALUE,
        ) { _, _ -> false }

        assertEquals(listOf(256u), store.requestedLimits)
    }

    @Test
    fun scanInBatchesStopsAtTargetLimit() = runTest {
        val store = RecordingScanByteStore(rowsPerScan = 2)
        var processed = 0

        store.scanInBatches(
            storeName = "rows",
            targetLimit = 2u,
        ) { _, _ ->
            processed++
            true
        }

        assertEquals(2, processed)
        assertEquals(listOf(2u), store.requestedLimits)
    }
}

private class RecordingScanByteStore(
    private val rowsPerScan: Int = 1,
) : IndexedDbByteStore {
    val requestedLimits = mutableListOf<UInt>()

    override suspend fun get(storeName: String, key: ByteArray) = null

    override suspend fun put(storeName: String, key: ByteArray, value: ByteArray) = Unit

    override suspend fun delete(storeName: String, key: ByteArray) = Unit

    override suspend fun scan(
        storeName: String,
        startKey: ByteArray?,
        includeStart: Boolean,
        endKey: ByteArray?,
        includeEnd: Boolean,
        reverse: Boolean,
        limit: UInt,
    ): List<Pair<ByteArray, ByteArray>> {
        requestedLimits += limit
        return List(minOf(rowsPerScan.toUInt(), limit).toInt()) { index -> byteArrayOf(index.toByte()) to byteArrayOf(index.toByte()) }
    }

    override suspend fun close() = Unit
}

private fun ByteArray.nextPrefixUpperBound(): ByteArray? {
    val next = copyOf()
    for (index in next.lastIndex downTo 0) {
        if (next[index] != 0xFF.toByte()) {
            next[index]++
            return next
        }
    }
    return null
}
