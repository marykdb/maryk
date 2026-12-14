package maryk.datastore.foundationdb

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.properties.types.Key
import maryk.core.properties.types.Bytes
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.foundationdb.processors.helpers.awaitResult
import maryk.datastore.foundationdb.processors.helpers.packKey
import maryk.datastore.test.HistoricFallbackCleanupRecord
import maryk.datastore.test.UniqueModel
import maryk.datastore.test.UniqueModel.email
import maryk.datastore.test.assertHardDeleteCleansInitiallyAbsentFallback
import maryk.foundationdb.Range
import maryk.test.models.Option
import maryk.test.models.TestMarykModel
import maryk.test.models.TestMarykModel.int
import maryk.lib.extensions.compare.compareTo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid
import maryk.core.clock.HLC
import maryk.core.models.key
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.responses.AtomicStatus
import maryk.datastore.foundationdb.processors.helpers.encodeZeroFreeUsing01
import maryk.datastore.foundationdb.processors.helpers.getKeyByUniqueValue
import maryk.datastore.foundationdb.processors.helpers.packVersionedKey
import maryk.datastore.shared.TypeIndicator
import maryk.datastore.shared.backup
import maryk.datastore.shared.executeAtomic
import maryk.datastore.shared.restore
import maryk.datastore.test.AtomicRestoreBackup

class HistoricIndexTimeTravelTest {
    @Test
    fun cursorPagesSelectTheLatestEligibleMarkerAcrossReadBatches() = runTest(timeout = 3.minutes) {
        val model = EmptyIndexedStringModel
        val store = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "historic-marker-batches", Uuid.random().toString()),
            dataModelsById = mapOf(1u to model),
            keepAllVersions = true,
        )
        try {
            val low = "\u0000"
            val high = "z\u0000"
            val reference = model.value.ref()
            val (fixed, moving) = store.execute(model.add(
                model.create { value with "middle" }, model.create { value with low },
            )).statuses.map { assertIs<AddSuccess<EmptyIndexedStringModel>>(it) }
            val revisions = (1..9).map { step ->
                val value = if (step % 2 == 0) low else high
                val result = store.execute(model.change(moving.key.change(Change(reference with value))))
                assertIs<ChangeSuccess<EmptyIndexedStringModel>>(result.statuses.single()).version to value
            }
            // A limit of one starts with a one-marker read. Neither the marker
            // at the read boundary nor the last one stored is necessarily visible.
            for ((version, value) in revisions) {
                val expected = if (value == low) listOf(moving.key, fixed.key) else listOf(fixed.key, moving.key)
                for ((order, keys) in listOf(reference.ascending() to expected, reference.descending() to expected.reversed())) {
                    val first = store.execute(model.scan(order = order, toVersion = version, limit = 1u))
                    val second = store.execute(model.scan(
                        order = order, toVersion = version, limit = 1u, cursor = checkNotNull(first.nextCursor),
                    ))
                    assertEquals(keys, listOf(first.values.single().key, second.values.single().key), "at $version, $order")
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun hardDeleteRemovesHistoricalFallbackForAnInitiallyAbsentValue() = runTest(timeout = 3.minutes) {
        val path = listOf("maryk", "test", "historic-index-optional-fallback-cleanup", Uuid.random().toString())
        suspend fun open() = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to HistoricFallbackCleanupRecord))
        fun FoundationDBDataStore.rows(): List<Pair<Bytes, Bytes>> {
            val dirs = getTableDirs(1u) as HistoricTableDirectories
            return runTransaction(1u) { tr ->
                tr.getRange(Range.startsWith(dirs.historicIndexPrefix)).asList().awaitResult().map { Bytes(it.key) to Bytes(it.value) }
            }
        }

        val store = open()
        val expected = try {
            assertHardDeleteCleansInitiallyAbsentFallback(store, store::rows)
        } finally {
            store.close()
        }
        val reopened = open()
        try {
            assertEquals(expected, reopened.rows())
        } finally {
            reopened.close()
        }
    }

    @Test
    fun hardDeleteRemovesFormerIndexRowsAndTheirReleaseMarkers() = runTest(timeout = 3.minutes) {
        val path = listOf("maryk", "test", "historic-index-owned-revisions", Uuid.random().toString())
        suspend fun open() = FoundationDBDataStore.open(directoryPath = path, dataModelsById = mapOf(1u to TestMarykModel))
        fun FoundationDBDataStore.rows(): List<Pair<Bytes, Bytes>> {
            val dirs = getTableDirs(1u) as HistoricTableDirectories
            return runTransaction(1u) { tr ->
                tr.getRange(Range.startsWith(dirs.historicIndexPrefix)).asList().awaitResult().map { Bytes(it.key) to Bytes(it.value) }
            }
        }
        fun record(sequence: UInt) = TestMarykModel.create {
            int with 5
            uint with sequence
            double with 1.2
            dateTime with LocalDateTime(2024, 1, 1, 0, 0)
            bool with true
            enum with Option.V1
        }
        val store = open()
        var reopened: FoundationDBDataStore? = null
        try {
            assertIs<AddSuccess<TestMarykModel>>(store.execute(TestMarykModel.add(record(1u))).statuses.single())
            val survivingRows = store.rows()
            val added = assertIs<AddSuccess<TestMarykModel>>(store.execute(TestMarykModel.add(record(2u))).statuses.single())
            assertIs<ChangeSuccess<TestMarykModel>>(store.execute(TestMarykModel.change(added.key.change(
                Change(int.ref() with 6),
            ))).statuses.single())
            assertNotEquals(survivingRows, store.rows())
            assertIs<DeleteSuccess<TestMarykModel>>(store.execute(TestMarykModel.delete(added.key, hardDelete = true)).statuses.single())
            assertEquals(survivingRows, store.rows())
            store.close()
            reopened = open()
            assertEquals(survivingRows, reopened.rows())
        } finally {
            reopened?.close()
            store.close()
        }
    }

    @Test
    fun historicIndexScanSkipsRemovedPrimaryQualifier() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "historic-index-scan", Uuid.random().toString()),
            dataModelsById = mapOf(1u to TestMarykModel),
            keepAllVersions = true,
        )

        try {
            val addStatus = assertIs<AddSuccess<TestMarykModel>>(
                store.execute(
                    TestMarykModel.add(
                        TestMarykModel.create {
                            int with 5
                            uint with 1u
                            double with 1.2
                            dateTime with LocalDateTime(2024, 1, 1, 0, 0)
                            bool with true
                        }
                    )
                ).statuses.single()
            )

            val beforeChange = store.execute(
                TestMarykModel.scan(
                    where = Equals(int.ref() with 5),
                    toVersion = addStatus.version
                )
            )
            assertEquals(1, beforeChange.values.size)
            assertEquals(addStatus.key, beforeChange.values.single().key)

            val changeStatus = assertIs<ChangeSuccess<TestMarykModel>>(
                store.execute(
                    TestMarykModel.change(
                        addStatus.key.change(
                            Change(
                                int.ref() with 4
                            )
                        )
                    )
                ).statuses.single()
            )

            val afterChange = store.execute(
                TestMarykModel.scan(
                    where = Equals(int.ref() with 5),
                    toVersion = changeStatus.version
                )
            )
            assertEquals(0, afterChange.values.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun historicUniqueScanSkipsRemovedUniqueValue() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "historic-unique-scan", Uuid.random().toString()),
            dataModelsById = mapOf(1u to UniqueModel),
            keepAllVersions = true,
        )

        try {
            val addStatus = assertIs<AddSuccess<UniqueModel>>(
                store.execute(
                    UniqueModel.add(
                        UniqueModel.create {
                            email with "old@test.com"
                        }
                    )
                ).statuses.single()
            )

            val beforeChange = store.execute(
                UniqueModel.scan(
                    where = Equals(email.ref() with "old@test.com"),
                    toVersion = addStatus.version
                )
            )
            assertEquals(1, beforeChange.values.size)
            assertEquals(addStatus.key, beforeChange.values.single().key)

            val changeStatus = assertIs<ChangeSuccess<UniqueModel>>(
                store.execute(
                    UniqueModel.change(
                        addStatus.key.change(
                            Change(
                                email.ref() with "new@test.com"
                            )
                        )
                    )
                ).statuses.single()
            )

            val afterChange = store.execute(
                UniqueModel.scan(
                    where = Equals(email.ref() with "old@test.com"),
                    toVersion = changeStatus.version
                )
            )
            assertEquals(0, afterChange.values.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun historicUniqueErasureAndPortableRepairPreserveOwnershipIntervals() = runTest(timeout = 3.minutes) {
        suspend fun open(): FoundationDBDataStore = FoundationDBDataStore.open(
            directoryPath = listOf("maryk", "test", "historic-unique-transfer", Uuid.random().toString()),
            dataModelsById = mapOf(1u to UniqueModel),
            keepAllVersions = true,
        )

        val property = UniqueModel.ref { email }
        val address = "transfer@test.com"
        val reference = property.toStorageByteArray() + byteArrayOf(TypeIndicator.NoTypeIndicator.byte) + address.encodeToByteArray()
        fun values(address: String) = UniqueModel.create { email with address }
        fun FoundationDBDataStore.owner(version: ULong, lookup: ByteArray = reference): Key<UniqueModel>? {
            var owner: Key<UniqueModel>? = null
            val directories = getTableDirs(UniqueModel)
            runTransaction(1u) { tr ->
                tr.getKeyByUniqueValue(directories, lookup, UniqueModel.Meta.keyByteSize, version) { bytes, offset, size, _ ->
                    owner = UniqueModel.key(bytes.copyOfRange(offset, offset + size))
                }
            }
            return owner
        }

        val source = open()
        try {
            val previous = assertIs<AddSuccess<UniqueModel>>(source.execute(UniqueModel.add(values(address))).statuses.single())
            val receivingKey = UniqueModel.key(ByteArray(UniqueModel.Meta.keyByteSize) { 1 })
            val transfer = source.executeAtomic(AtomicRequest("historic-transfer",
                UniqueModel.change(previous.key.change(Change(property with "replacement@test.com"))),
                UniqueModel.add(receivingKey to values(address)),
            ))
            assertEquals(AtomicStatus.Committed, transfer.status)
            val moved = source.execute(UniqueModel.get(receivingKey)).values.single().lastVersion
            assertEquals(receivingKey, source.owner(moved))
            val erased = assertIs<DeleteSuccess<UniqueModel>>(source.execute(UniqueModel.delete(receivingKey, hardDelete = true)).statuses.single()).version
            val reclaimed = assertIs<AddSuccess<UniqueModel>>(source.execute(UniqueModel.add(values(address))).statuses.single())
            val released = assertIs<ChangeSuccess<UniqueModel>>(source.execute(UniqueModel.change(
                reclaimed.key.change(Change(property with "another@test.com")),
            )).statuses.single()).version
            val reused = assertIs<AddSuccess<UniqueModel>>(source.execute(UniqueModel.add(receivingKey to values(address))).statuses.single())

            val bounds = listOf(
                previous.version to previous.key, moved - 1uL to previous.key,
                moved to null, erased to null, reclaimed.version to reclaimed.key,
                released to null, reused.version to receivingKey,
            )
            suspend fun assertOwnership(store: FoundationDBDataStore) {
                for ((version, expected) in bounds) {
                    val primary = store.execute(UniqueModel.get(previous.key, receivingKey, reclaimed.key, toVersion = version)).values
                        .filter { it.values { email } == address }.map { it.key }
                    val query = store.execute(UniqueModel.scan(where = Equals(property with address), toVersion = version))
                    assertEquals(listOfNotNull(expected), primary, "Primary rows at $version")
                    assertEquals(expected, store.owner(version), "Historic unique owner at $version")
                    assertEquals(primary, query.values.map { it.key }, "Unique scan at $version")
                }
            }
            assertOwnership(source)

            // Reproduce the old physical erasure without modifying the primary evidence.
            val directories = source.getTableDirs(UniqueModel) as HistoricTableDirectories
            source.runTransaction(1u) { tr ->
                tr.clear(packVersionedKey(directories.historicUniquePrefix, encodeZeroFreeUsing01(reference),
                    version = HLC.toStorageBytes(HLC(moved))))
            }
            assertEquals(previous.key, source.owner(moved))
            val archive = AtomicRestoreBackup()
            source.backup(archive, snapshotVersion = reused.version + 1uL, batchSize = 1u)
            val target = open()
            try {
                target.restore(archive)
                assertOwnership(target)
            } finally {
                target.close()
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun hardDeleteRemovesHistoricUniqueLookupsBeforeDeletion() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "historic-unique-hard-delete", Uuid.random().toString()),
            dataModelsById = mapOf(1u to UniqueModel),
            keepAllVersions = true,
        )

        try {
            val addStatus = assertIs<AddSuccess<UniqueModel>>(
                store.execute(
                    UniqueModel.add(
                        UniqueModel.create {
                            email with "old@test.com"
                        }
                    )
                ).statuses.single()
            )

            val changeStatus = assertIs<ChangeSuccess<UniqueModel>>(
                store.execute(
                    UniqueModel.change(
                        addStatus.key.change(
                            Change(
                                email.ref() with "new@test.com"
                            )
                        )
                    )
                ).statuses.single()
            )

            val deleteStatus = assertIs<DeleteSuccess<UniqueModel>>(
                store.execute(
                    UniqueModel.delete(addStatus.key, hardDelete = true)
                ).statuses.single()
            )

            assertEquals(0, store.execute(
                UniqueModel.scan(
                    where = Equals(email.ref() with "old@test.com"),
                    toVersion = addStatus.version
                )
            ).values.size)

            assertEquals(0, store.execute(
                UniqueModel.scan(
                    where = Equals(email.ref() with "new@test.com"),
                    toVersion = changeStatus.version
                )
            ).values.size)

            assertEquals(0, store.execute(
                UniqueModel.scan(
                    where = Equals(email.ref() with "old@test.com"),
                    toVersion = deleteStatus.version
                )
            ).values.size)

            assertEquals(0, store.execute(
                UniqueModel.scan(
                    where = Equals(email.ref() with "new@test.com"),
                    toVersion = deleteStatus.version
                )
            ).values.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun historicGetDistinguishesEmptyStringFromDeleteTombstone() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "historic-empty-string-delete", Uuid.random().toString()),
            dataModelsById = mapOf(1u to UniqueModel),
            keepAllVersions = true,
        )

        try {
            val addStatus = assertIs<AddSuccess<UniqueModel>>(
                store.execute(
                    UniqueModel.add(
                        UniqueModel.create {
                            email with ""
                        }
                    )
                ).statuses.single()
            )

            val beforeDelete = store.execute(
                UniqueModel.get(
                    addStatus.key,
                    toVersion = addStatus.version
                )
            )
            assertEquals(1, beforeDelete.values.size)
            assertEquals("", beforeDelete.values.single().values { email })

            val deleteStatus = assertIs<DeleteSuccess<UniqueModel>>(
                store.execute(
                    UniqueModel.delete(addStatus.key)
                ).statuses.single()
            )

            val afterDelete = store.execute(
                UniqueModel.get(
                    addStatus.key,
                    toVersion = deleteStatus.version
                )
            )
            assertEquals(0, afterDelete.values.size)
        } finally {
            store.close()
        }
    }

    @Test
    fun historicIndexStartKeyFallbackAllowsEmptyIndexValue() = runTest(timeout = 3.minutes) {
        val store = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = listOf("maryk", "test", "historic-empty-index-start-key", Uuid.random().toString()),
            dataModelsById = mapOf(1u to EmptyIndexedStringModel),
            keepAllVersions = true,
        )

        try {
            val addStatuses = store.execute(
                EmptyIndexedStringModel.add(
                    EmptyIndexedStringModel.create {
                        value with ""
                    },
                    EmptyIndexedStringModel.create {
                        value with ""
                    }
                )
            ).statuses.map { assertIs<AddSuccess<EmptyIndexedStringModel>>(it) }

            val startStatus = addStatuses.maxWith { left, right -> left.key.bytes compareTo right.key.bytes }
            val tableDirs = store.getTableDirs(EmptyIndexedStringModel)
            val reference = EmptyIndexedStringModel.ref { value }.toStorageByteArray()
            val valueKey = packKey(tableDirs.tablePrefix, startStatus.key.bytes + reference)

            store.runTransaction { tr ->
                val current = tr.get(valueKey).awaitResult()!!
                tr.set(valueKey, current + byteArrayOf(1))
            }

            val response = store.execute(
                EmptyIndexedStringModel.scan(
                    startKey = startStatus.key,
                    toVersion = addStatuses.maxOf { it.version },
                    order = EmptyIndexedStringModel.ref { value }.ascending()
                )
            )

            assertEquals(listOf(startStatus.key), response.values.map { it.key })
        } finally {
            store.close()
        }
    }

    @Test
    fun hardDeleteCleanupFallsBackToModelUniqueDefinitionsWhenMarkerIsMissing() = runTest(timeout = 3.minutes) {
        val directory = listOf("maryk", "test", "historic-unique-missing-marker", Uuid.random().toString())
        lateinit var key: Key<UniqueModel>

        FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = directory,
            dataModelsById = mapOf(1u to UniqueModel),
            keepAllVersions = true,
        ).let { store ->
            try {
                key = assertIs<AddSuccess<UniqueModel>>(
                    store.execute(
                        UniqueModel.add(
                            UniqueModel.create {
                                email with "markerless@test.com"
                            }
                        )
                    ).statuses.single()
                ).key

                val tableDirs = store.getTableDirs(UniqueModel)
                val uniqueDefinitionMarker = byteArrayOf(0) + UniqueModel.ref { email }.toStorageByteArray()
                store.runTransaction { tr ->
                    tr.clear(packKey(tableDirs.uniquePrefix, uniqueDefinitionMarker))
                }
            } finally {
                store.close()
            }
        }

        val reopened = FoundationDBDataStore.open(
            fdbClusterFilePath = "./fdb.cluster",
            directoryPath = directory,
            dataModelsById = mapOf(1u to UniqueModel),
            keepAllVersions = true,
        )
        try {
            assertIs<DeleteSuccess<UniqueModel>>(
                reopened.execute(
                    UniqueModel.delete(key, hardDelete = true)
                ).statuses.single()
            )

            assertIs<AddSuccess<UniqueModel>>(
                reopened.execute(
                    UniqueModel.add(
                        UniqueModel.create {
                            email with "markerless@test.com"
                        }
                    )
                ).statuses.single()
            )
        } finally {
            reopened.close()
        }
    }
}

object EmptyIndexedStringModel : RootDataModel<EmptyIndexedStringModel>(
    indexes = {
        EmptyIndexedStringModel.run {
            listOf(value.ref())
        }
    }
) {
    val value by string(1u)
}
