package maryk.datastore.rocksdb

import kotlinx.coroutines.test.runTest
import maryk.core.clock.HLC
import maryk.core.exceptions.StorageException
import maryk.core.extensions.bytes.invert
import maryk.core.models.graph
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.properties.types.Bytes
import maryk.core.query.requests.add
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.createTestDBFolder
import maryk.lib.bytes.combineToByteArray
import maryk.datastore.rocksdb.processors.helpers.createIndexKey
import maryk.datastore.rocksdb.processors.helpers.createHistoricIndexKey
import maryk.datastore.rocksdb.processors.helpers.toReversedVersionBytes
import maryk.deleteFolder
import maryk.test.models.AnyValueSetIndexModel
import maryk.test.models.Person
import maryk.test.models.Person.firstName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class MalformedIndexRowRocksDBTest {
    @Test
    fun malformedCompositeIndexRowIsSkippedDuringScan() = runTest {
        val folder = createTestDBFolder("malformed-index-row-scan")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to Person),
            )

            val person = Person.create {
                firstName with "Jurriaan"
                surname with "Mous"
            }

            val addStatus = assertIs<AddSuccess<Person>>(store.execute(Person.add(person)).statuses.single())
            val index = Person.Meta.indexes!!.single()
            val columnFamilies = store.getColumnFamilies(Person)

            // Value bytes with no decodable trailing varints. Scan should skip this row.
            val malformedValueAndKey = byteArrayOf('a'.code.toByte(), 0x80.toByte()) + addStatus.key.bytes

            store.db.put(
                columnFamilies.index,
                createIndexKey(index.referenceStorageByteArray.bytes, malformedValueAndKey),
                byteArrayOf()
            )

            val scanResponse = store.execute(
                Person.scan(
                    order = Orders(
                        Person.ref { surname }.ascending(),
                        Person.ref { firstName }.ascending()
                    )
                )
            )

            assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
            assertEquals(1, scanResponse.values.size)
            assertEquals(person, scanResponse.values.single().values)
            assertEquals(addStatus.key, scanResponse.values.single().key)

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun danglingCurrentIndexRowDoesNotConsumeScanLimit() = runTest {
        val folder = createTestDBFolder("dangling-index-row-scan-limit")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to Person),
            )

            val person = Person.create {
                firstName with "A"
                surname with "Able"
            }

            val addStatus = assertIs<AddSuccess<Person>>(store.execute(Person.add(person)).statuses.single())
            val index = Person.Meta.indexes!!.single()
            val columnFamilies = store.getColumnFamilies(Person)
            val danglingKey = ByteArray(addStatus.key.bytes.size)
            val danglingValueAndKey = index.toStorageByteArraysForIndex(
                Person.create {
                    firstName with "A"
                    surname with "Aardvark"
                },
                danglingKey
            ).single()

            store.db.put(
                columnFamilies.index,
                createIndexKey(index.referenceStorageByteArray.bytes, danglingValueAndKey),
                byteArrayOf()
            )

            val scanResponse = store.execute(
                Person.scan(
                    order = Orders(
                        Person.ref { surname }.ascending(),
                        Person.ref { firstName }.ascending()
                    ),
                    limit = 1u
                )
            )

            assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
            assertEquals(listOf(addStatus.key), scanResponse.values.map { it.key })
            assertEquals(listOf(person), scanResponse.values.map { it.values })

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun shorterHistoricQualifierDoesNotHideItsValidNeighbor() = runTest {
        val folder = createTestDBFolder("historic-prefix-neighbor")
        val model = AnyValueSetIndexModel
        try {
            val store = RocksDBDataStore.open(relativePath = folder, keepAllVersions = true, dataModelsById = mapOf(1u to model))
            try {
                val values = model.create {
                    name with "member"
                    setValues with setOf("\u0002member")
                }
                val added = assertIs<AddSuccess<AnyValueSetIndexModel>>(store.execute(model.add(values)).statuses.single())
                val index = model.Meta.indexes!!.single()
                val entry = index.toStorageByteArraysForIndex(values, added.key.bytes).single()
                // The third byte can serve as a length of two in a truncated index entry.
                assertEquals(2, entry[2].toInt())
                val shorter = entry.copyOf(3 + added.key.size)
                val historic = (store.getColumnFamilies(model) as HistoricTableColumnFamilies).historic.index
                store.db.put(historic, createHistoricIndexKey(index.referenceStorageByteArray.bytes, shorter,
                    added.version.toReversedVersionBytes()), byteArrayOf(0))
                val scan = store.execute(model.scan(toVersion = added.version, order = model.ref { setValues.any() }.ascending()))
                assertIs<FetchByIndexScan>(scan.dataFetchType)
                assertEquals(listOf(added.key), scan.values.map { it.key })
            } finally {
                store.close()
            }
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun malformedHistoricCompositeIndexRowIsSkippedDuringHistoricScan() = runTest {
        val folder = createTestDBFolder("malformed-historic-index-row-scan")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to Person),
            )

            val person = Person.create {
                firstName with "Jurriaan"
                surname with "Mous"
            }

            val addStatus = assertIs<AddSuccess<Person>>(store.execute(Person.add(person)).statuses.single())
            val index = Person.Meta.indexes!!.single()
            val columnFamilies = store.getColumnFamilies(Person) as HistoricTableColumnFamilies

            val malformedValueAndKey = byteArrayOf('a'.code.toByte(), 0x80.toByte()) + addStatus.key.bytes
            val version = addStatus.version.toReversedVersionBytes()
            val malformedHistoricKey = createHistoricIndexKey(
                index.referenceStorageByteArray.bytes,
                malformedValueAndKey,
                version
            ).also {
                it.invert(it.size - version.size)
            }

            store.db.put(columnFamilies.historic.index, malformedHistoricKey, byteArrayOf())

            val scanResponse = store.execute(
                Person.scan(
                    toVersion = addStatus.version,
                    order = Orders(
                        Person.ref { surname }.ascending(),
                        Person.ref { firstName }.ascending()
                    )
                )
            )

            assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
            assertEquals(1, scanResponse.values.size)
            assertEquals(person, scanResponse.values.single().values)
            assertEquals(addStatus.key, scanResponse.values.single().key)

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun malformedCurrentIndexedValueDoesNotBreakIndexStartKeyScan() = runTest {
        val folder = createTestDBFolder("malformed-current-indexed-start-key-scan")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to Person),
            )

            assertIs<AddSuccess<Person>>(store.execute(Person.add(Person.create {
                firstName with "A"
                surname with "Able"
            })).statuses.single())
            val second = assertIs<AddSuccess<Person>>(store.execute(Person.add(Person.create {
                firstName with "B"
                surname with "Baker"
            })).statuses.single()).key
            val third = assertIs<AddSuccess<Person>>(store.execute(Person.add(Person.create {
                firstName with "C"
                surname with "Clark"
            })).statuses.single()).key

            val columnFamilies = store.getColumnFamilies(Person)
            val surnameValueKey = second.bytes + Person.ref { surname }.toStorageByteArray()
            // A truncated type varint is malformed; appending a control character is a valid string.
            val currentSurname = store.db.get(columnFamilies.table, surnameValueKey)!!
            store.db.put(columnFamilies.table, surnameValueKey, currentSurname.copyOf(8) + byteArrayOf(0xff.toByte()))

            val scanResponse = store.execute(
                Person.scan(
                    startKey = second,
                    order = Orders(
                        Person.ref { surname }.ascending(),
                        Person.ref { firstName }.ascending()
                    ),
                    select = Person.graph { listOf(firstName) }
                )
            )

            assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
            assertEquals(listOf(second, third), scanResponse.values.map { it.key })
            assertEquals(listOf("B", "C"), scanResponse.values.map { it.values { firstName } })

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun malformedCurrentIndexedValueDoesNotBreakOrderedScanUpdates() = runTest {
        val folder = createTestDBFolder("malformed-current-indexed-scan-updates")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to Person),
            )

            val firstPerson = Person.create {
                firstName with "A"
                surname with "Able"
            }
            val first = assertIs<AddSuccess<Person>>(store.execute(Person.add(firstPerson)).statuses.single()).key
            val secondPerson = Person.create {
                firstName with "B"
                surname with "Baker"
            }
            val second = assertIs<AddSuccess<Person>>(store.execute(Person.add(secondPerson)).statuses.single()).key

            val columnFamilies = store.getColumnFamilies(Person)
            val surnameValueKey = second.bytes + Person.ref { surname }.toStorageByteArray()
            // A truncated type varint is malformed; appending a control character is a valid string.
            val currentSurname = store.db.get(columnFamilies.table, surnameValueKey)!!
            store.db.put(columnFamilies.table, surnameValueKey, currentSurname.copyOf(8) + byteArrayOf(0xff.toByte()))

            val updatesResponse = store.execute(
                Person.scanUpdates(
                    order = Orders(
                        Person.ref { surname }.ascending(),
                        Person.ref { firstName }.ascending()
                    ),
                    select = Person.graph { listOf(firstName) },
                    limit = 2u,
                )
            )

            val index = Person.Meta.indexes!!.single()
            assertIs<OrderedKeysUpdate<Person>>(updatesResponse.updates.first()).apply {
                assertEquals(listOf(first, second), keys)
                assertEquals(
                    listOf(
                        Bytes(index.toStorageByteArraysForIndex(firstPerson, first.bytes).single()),
                        Bytes(index.toStorageByteArraysForIndex(secondPerson, second.bytes).single())
                    ),
                    sortingKeys
                )
            }

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }

    @Test
    fun malformedHistoricIndexedValueDoesNotBreakHistoricIndexStartKeyScan() = runTest {
        val folder = createTestDBFolder("malformed-historic-indexed-start-key-scan")

        try {
            val store = RocksDBDataStore.open(
                relativePath = folder,
                keepAllVersions = true,
                dataModelsById = mapOf(1u to Person),
            )

            assertIs<AddSuccess<Person>>(store.execute(Person.add(Person.create {
                firstName with "A"
                surname with "Able"
            })).statuses.single())
            val secondPerson = Person.create {
                firstName with "B"
                surname with "Baker"
            }
            val secondStatus = assertIs<AddSuccess<Person>>(store.execute(Person.add(secondPerson)).statuses.single())

            val columnFamilies = store.getColumnFamilies(Person) as HistoricTableColumnFamilies
            val versionBytes = HLC.toStorageBytes(HLC(secondStatus.version))
            val historicSurnameKey = combineToByteArray(
                secondStatus.key.bytes,
                Person.ref { surname }.toStorageByteArray(),
                versionBytes
            ).apply {
                invert(size - versionBytes.size)
            }
            store.db.put(columnFamilies.historic.table, historicSurnameKey, byteArrayOf(0xff.toByte()))

            val request = Person.scan(
                startKey = secondStatus.key,
                toVersion = secondStatus.version,
                order = Orders(
                    Person.ref { surname }.ascending(),
                    Person.ref { firstName }.ascending()
                ),
                select = Person.graph { listOf(firstName) }
            )

            val scanResponse = store.execute(request)
            assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
            assertEquals(listOf(secondStatus.key), scanResponse.values.map { it.key })
            assertEquals(listOf("B"), scanResponse.values.map { it.values { firstName } })

            // With both historical sources damaged, a current index entry cannot locate a past page.
            val index = Person.Meta.indexes!!.single()
            val entry = index.toStorageByteArraysForIndex(secondPerson, secondStatus.key.bytes).single()
            val historicEntry = createHistoricIndexKey(index.referenceStorageByteArray.bytes, entry, secondStatus.version.toReversedVersionBytes())
            store.db.delete(columnFamilies.historic.index, historicEntry)
            assertFailsWith<StorageException> { store.execute(request) }

            store.close()
        } finally {
            deleteFolder(folder)
        }
    }
}
