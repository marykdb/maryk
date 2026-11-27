package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.models.RootDataModel
import maryk.core.models.key
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.filters.Equals
import maryk.core.query.pairs.with
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.scan
import maryk.core.query.requests.get
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.models.migration.MigrationException
import maryk.datastore.shared.migration.StorageFormatMetadataKey
import maryk.file.File
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.createTestDBFolder
import maryk.datastore.shared.executeAtomic
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.datastore.test.UniqueModel
import maryk.datastore.test.UniqueModel.email
import maryk.deleteFolder
import maryk.lib.extensions.compare.compareTo
import maryk.rocksdb.FlushOptions
import maryk.rocksdb.Options
import maryk.rocksdb.listColumnFamilies
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith

class HistoricUniqueTimeTravelTest {
    @Test
    fun rebuildsLegacyUniqueIndexFromPrimaryHistoryAndRetiresLegacyFamily() = runTest {
        val folder = createTestDBFolder("historic-unique-rebuild")
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, keepAllVersions = true, dataModelsById = mapOf(1u to UniqueModel))
        val short = ""
        val long = "x\u0000y-more-bytes-than-the-record-key"
        try {
            val initial = open()
            val legacy = RocksDBBlockCache()
            val added: AddSuccess<UniqueModel>
            val receiver = UniqueModel.key(ByteArray(UniqueModel.Meta.keyByteSize) { 42 })
            val transferredAt: ULong
            try {
                added = assertIs<AddSuccess<UniqueModel>>(initial.execute(UniqueModel.add(UniqueModel.create {
                    email with short
                })).statuses.single())
                val transfer = initial.executeAtomic(AtomicRequest("historic-unique-layout-transfer",
                    UniqueModel.change(added.key.change(Change(email.ref() with long))),
                    UniqueModel.add(receiver to UniqueModel.create { email with short }),
                ))
                assertEquals(AtomicStatus.Committed, transfer.status)
                transferredAt = initial.execute(UniqueModel.get(receiver)).values.single().lastVersion
                val noOp = initial.processUpdate(UpdateResponse(UniqueModel, ChangeUpdate(
                    receiver, transferredAt + 1uL, 0, listOf(Change(email.ref() with short)),
                )))
                assertIs<ChangeSuccess<UniqueModel>>(assertIs<ChangeResponse<UniqueModel>>(noOp.result).statuses.single())
                assertEquals(transferredAt + 1uL, initial.execute(UniqueModel.get(receiver)).values.single().lastVersion)
                val family = initial.getColumnFamilies(1u) as HistoricTableColumnFamilies
                // Emulate a legacy store with a lost derived index and partial output from an interrupted rebuild.
                initial.db.createColumnFamily(
                    TableType.HistoricUnique.getDescriptor(1u, 2, legacy.createVersionedColumnFamilyOptions(UniqueModel.Meta.keyByteSize)),
                ).close()
                DBIterator(initial.db.newIterator(family.historic.unique, initial.maintenanceReadOptions)).use { entries ->
                    entries.seekToFirst()
                    while (entries.isValid()) {
                        initial.db.delete(family.historic.unique, entries.key())
                        entries.next()
                    }
                }
                initial.db.put(family.historic.unique, byteArrayOf(42), byteArrayOf(7))
                initial.db.delete(initial.transactionMetadataHandle, StorageFormatMetadataKey)
                FlushOptions().setWaitForFlush(true).use { initial.db.flush(it, family.historic.table) }
            } finally {
                initial.close()
                legacy.close()
            }

            repeat(2) {
                val reopened = open()
                try {
                    val family = reopened.getColumnFamilies(1u) as HistoricTableColumnFamilies
                    assertTrue(reopened.db.keyExists(family.model, FramedHistoricUniqueReadyKey))
                    assertFalse(reopened.db.keyExists(family.historic.unique, byteArrayOf(42)))
                    FlushOptions().setWaitForFlush(true).use { reopened.db.flush(it, family.historic.unique) }
                    reopened.db.compactRange(family.historic.unique)
                    suspend fun owners(value: String, version: ULong) = reopened.execute(
                        UniqueModel.scan(where = Equals(email.ref() with value), toVersion = version),
                    ).values.map { it.key }
                    assertEquals(listOf(added.key), owners(short, added.version))
                    assertEquals(emptyList(), owners(long, added.version))
                    assertEquals(listOf(receiver), owners(short, transferredAt))
                    assertEquals(listOf(added.key), owners(long, transferredAt))
                } finally {
                    reopened.close()
                }
            }
            Options().use { options ->
                assertFalse(listColumnFamilies(options, folder).any { it.contentEquals(TableType.HistoricUnique.getName(1u)) })
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun failedLegacyRebuildLeavesOldMetadataAndColumnFamily() = runTest {
        val folder = createTestDBFolder("historic-unique-rebuild-failure")
        suspend fun open() = RocksDBDataStore.open(relativePath = folder, keepAllVersions = true, dataModelsById = mapOf(1u to UniqueModel))
        try {
            val initial = open()
            val cache = RocksDBBlockCache()
            try {
                val added = assertIs<AddSuccess<UniqueModel>>(initial.execute(
                    UniqueModel.add(UniqueModel.create { email with "original" }),
                ).statuses.single())
                val changed = assertIs<ChangeSuccess<UniqueModel>>(initial.execute(
                    UniqueModel.change(added.key.change(Change(email.ref() with "different"))),
                ).statuses.single())
                val families = initial.getColumnFamilies(1u) as HistoricTableColumnFamilies
                val lostCell = added.key.bytes + email.ref().toStorageByteArray() + changed.version.toReversedVersionBytes()
                initial.db.delete(families.historic.table, lostCell)
                initial.db.createColumnFamily(TableType.HistoricUnique.getDescriptor(
                    1u, 2, cache.createVersionedColumnFamilyOptions(UniqueModel.Meta.keyByteSize),
                )).close()
            } finally {
                initial.close()
                cache.close()
            }
            val meta = "$folder/MARYK_META.yml"
            val oldMetadata = requireNotNull(File.readText(meta)).replace("version: 3", "version: 2")
            File.writeText(meta, oldMetadata)
            assertFailsWith<MigrationException> { open().close() }
            assertEquals(oldMetadata, File.readText(meta))
            Options().use { options ->
                assertTrue(listColumnFamilies(options, folder).any { it.contentEquals(TableType.HistoricUnique.getName(1u)) })
            }
        } finally { deleteFolder(folder) }
    }

    @Test
    fun historicUniqueScanSkipsRemovedUniqueValue() = runTest {
        val folder = createTestDBFolder("historic-unique-scan")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to UniqueModel),
            )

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

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun hardDeleteRemovesHistoricUniqueLookupsBeforeDeletion() = runTest {
        val folder = createTestDBFolder("historic-unique-hard-delete")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to UniqueModel),
            )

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

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun historicIndexStartKeyFallbackAllowsEmptyIndexValue() = runTest {
        val folder = createTestDBFolder("historic-empty-index-start-key")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to EmptyIndexedStringModel),
            )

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
            val columnFamilies = store.getColumnFamilies(EmptyIndexedStringModel)
            val reference = EmptyIndexedStringModel.ref { value }.toStorageByteArray()
            val valueKey = startStatus.key.bytes + reference
            val current = store.db.get(columnFamilies.table, valueKey)!!
            store.db.put(columnFamilies.table, valueKey, current + byteArrayOf(1))

            val response = store.execute(
                EmptyIndexedStringModel.scan(
                    startKey = startStatus.key,
                    toVersion = addStatuses.maxOf { it.version },
                    order = EmptyIndexedStringModel.ref { value }.ascending()
                )
            )

            assertEquals(listOf(startStatus.key), response.values.map { it.key })

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }
}

private object EmptyIndexedStringModel : RootDataModel<EmptyIndexedStringModel>(
    indexes = {
        EmptyIndexedStringModel.run {
            listOf(
                value.ref()
            )
        }
    }
) {
    val value by string(
        index = 1u
    )
}
