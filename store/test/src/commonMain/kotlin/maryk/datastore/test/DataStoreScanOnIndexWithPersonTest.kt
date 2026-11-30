package maryk.datastore.test

import maryk.core.properties.types.Key
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.RegEx
import maryk.core.query.filters.ValueIn
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import maryk.test.models.Person
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.expect

class DataStoreScanOnIndexWithPersonTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val keys = mutableListOf<Key<Person>>()
    private var highestCreationVersion = ULong.MIN_VALUE

    override val allTests = mapOf(
        "executeIndexScanRequestWithPerson" to ::executeIndexScanRequestWithPerson,
        "executeIndexScanFilterRequestWithPerson" to ::executeIndexScanFilterRequestWithPerson,
        "executeIndexScanFilterSpecificRequestWithPerson" to ::executeIndexScanFilterSpecificRequestWithPerson,
        "executeHistoricIndexScanFilterSpecificRequestWithPerson" to ::executeHistoricIndexScanFilterSpecificRequestWithPerson,
        "paginatesCompoundIndexWithLeadingRegex" to ::paginatesCompoundIndexWithLeadingRegex,
    )

    private val persons = arrayOf(
        Person.create {
            firstName with "Jurriaan"
            surname with "Mous"
        },
        Person.create {
            firstName with "Karel"
            surname with "Kastens"
        },
        Person.create {
            firstName with "Ariël"
            surname with "Kastens"
        },
        Person.create {
            firstName with "Ti"
            surname with "Tockle"
        },
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            Person.add(*persons)
        )
        addResponse.statuses.forEach { status ->
            val response = assertStatusIs<AddSuccess<Person>>(status)
            keys.add(response.key)
            if (response.version > highestCreationVersion) {
                // Add lowest version for scan test
                highestCreationVersion = response.version
            }
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            Person.delete(*keys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        keys.clear()
        highestCreationVersion = ULong.MIN_VALUE
    }

    private suspend fun executeIndexScanRequestWithPerson() {
        val scanResponse = dataStore.execute(
            Person.scan(
                order = Orders(Person.ref { surname }.ascending(), Person.ref { firstName }.ascending())
            )
        )

        expect(4) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = Person.Meta.indexes!!.single().referenceStorageByteArray.bytes,
            startKey = byteArrayOf(),
            stopKey = byteArrayOf(),
        )) { scanResponse.dataFetchType }

        // Sorted on name
        scanResponse.values[0].let {
            expect(persons[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[1].let {
            expect(persons[1]) { it.values }
            expect(keys[1]) { it.key }
        }
        scanResponse.values[2].let {
            expect(persons[0]) { it.values }
            expect(keys[0]) { it.key }
        }
        scanResponse.values[3].let {
            expect(persons[3]) { it.values }
            expect(keys[3]) { it.key }
        }
    }

    private suspend fun executeIndexScanFilterRequestWithPerson() {
        val scanResponse = dataStore.execute(
            Person.scan(
                where = Equals(
                    Person.ref { surname } with "Kastens",
                ),
                order = Orders(Person.ref { surname }.ascending(), Person.ref { firstName }.ascending()),
            )
        )

        expect(2) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = Person.Meta.indexes!!.single().referenceStorageByteArray.bytes,
            startKey = "00ff4b00ff6100ff7300ff7400ff6500ff6e00ff730000".hexToByteArray(),
            stopKey = "00ff4b00ff6100ff7300ff7400ff6500ff6e00ff730001".hexToByteArray(),
        )) { scanResponse.dataFetchType }

        // Sorted on name
        scanResponse.values[0].let {
            expect(persons[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[1].let {
            expect(persons[1]) { it.values }
            expect(keys[1]) { it.key }
        }
    }

    private suspend fun executeIndexScanFilterSpecificRequestWithPerson() {
        val scanResponse = dataStore.execute(
            Person.scan(
                where = Equals(
                    Person.ref { firstName } with "Karel",
                    Person.ref { surname } with "Kastens",
                ),
            )
        )

        expect(1) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = Person.Meta.indexes!!.single().referenceStorageByteArray.bytes,
            startKey = "00ff4b00ff6100ff7300ff7400ff6500ff6e00ff73000000ff4b00ff6100ff7200ff6500ff6c0000".hexToByteArray(),
            stopKey = "00ff4b00ff6100ff7300ff7400ff6500ff6e00ff73000000ff4b00ff6100ff7200ff6500ff6c0001".hexToByteArray(),
        )) { scanResponse.dataFetchType }

        // Sorted on name
        scanResponse.values[0].let {
            expect(persons[1]) { it.values }
            expect(keys[1]) { it.key }
        }
    }

    private suspend fun executeHistoricIndexScanFilterSpecificRequestWithPerson() {
        if (!dataStore.keepAllVersions) return

        val scanResponse = dataStore.execute(
            Person.scan(
                where = Equals(
                    Person.ref { firstName } with "Karel",
                    Person.ref { surname } with "Kastens",
                ),
                toVersion = highestCreationVersion
            )
        )

        expect(1) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = Person.Meta.indexes!!.single().referenceStorageByteArray.bytes,
            startKey = "00ff4b00ff6100ff7300ff7400ff6500ff6e00ff73000000ff4b00ff6100ff7200ff6500ff6c0000".hexToByteArray(),
            stopKey = "00ff4b00ff6100ff7300ff7400ff6500ff6e00ff73000000ff4b00ff6100ff7200ff6500ff6c0001".hexToByteArray(),
        )) { scanResponse.dataFetchType }

        scanResponse.values[0].let {
            expect(persons[1]) { it.values }
            expect(keys[1]) { it.key }
        }
    }

    private suspend fun paginatesCompoundIndexWithLeadingRegex() {
        val surnameRef = Person.ref { surname }
        val firstNameRef = Person.ref { firstName }
        val added = dataStore.execute(Person.add(*listOf(
            "Ada" to "Zimmer",
            "Ada" to "Zola",
            "Ada" to "Ames",
            "Ida" to "Zilke",
        ).map { (givenName, familyName) ->
            Person.create {
                firstName with givenName
                surname with familyName
            }
        }.toTypedArray())).statuses.map { assertStatusIs<AddSuccess<Person>>(it).key }
        keys += added

        val byKey = dataStore.execute(Person.get(*added.toTypedArray())).values
        assertEquals(added.toSet(), byKey.map { it.key }.toSet())
        val regex = Regex("Z.*")
        val expected = byKey.filter {
            regex.matches(it.values[surnameRef]!!) && it.values[firstNameRef] == "Ada"
        }.sortedBy { it.values[surnameRef] }.map { it.key }
        assertEquals(2, expected.size)

        for (descending in listOf(false, true)) {
            val order = if (descending) Orders(surnameRef.descending(), firstNameRef.descending())
                else Orders(surnameRef.ascending(), firstNameRef.ascending())
            for (predicate in listOf(Equals(firstNameRef with "Ada"), ValueIn(firstNameRef with setOf("Ada", "Eva")))) {
                val filter = And(RegEx(surnameRef with regex), predicate)
                val actual = mutableListOf<Key<Person>>()
                var page = dataStore.execute(Person.scan(where = filter, order = order, limit = 1u))
                var pages = 0
                while (true) {
                    assertTrue(++pages <= expected.size + 1, "Cursor traversal must terminate")
                    assertIs<FetchByIndexScan>(page.dataFetchType)
                    assertTrue(page.values.size <= 1)
                    actual += page.values.map { it.key }
                    val cursor = page.nextCursor ?: break
                    page = dataStore.execute(Person.scan(where = filter, order = order, limit = 1u, cursor = cursor))
                }
                assertEquals(if (descending) expected.asReversed() else expected, actual)
            }
        }
    }
}
