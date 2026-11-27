package maryk.datastore.test

import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.properties.types.Key
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.filters.GreaterThan
import maryk.core.query.filters.Matches
import maryk.core.query.filters.MatchesPrefix
import maryk.core.query.filters.MatchesRegEx
import maryk.core.query.filters.Or
import maryk.core.query.filters.Prefix
import maryk.core.query.filters.RegEx
import maryk.core.query.orders.Direction
import maryk.core.query.orders.Order
import maryk.core.query.orders.Orders
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.IsDataStore
import maryk.test.models.CaseInsensitivePerson
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.expect

class DataStoreScanOnNormalizeIndexTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val keys = mutableListOf<Key<CaseInsensitivePerson>>()
    private var initialVersion: ULong? = null

    override val allTests = mapOf(
        "executeIndexScanRequestOnNormalizeIndex" to ::executeIndexScanRequestOnNormalizeIndex,
        "executeIndexEqualsScanRequestOnNormalizeIndex" to ::executeIndexEqualsScanRequestOnNormalizeIndex,
        "executeIndexPrefixScanRequestOnNormalizeIndex" to ::executeIndexPrefixScanRequestOnNormalizeIndex,
        "executeIndexRegexScanRequestOnNormalizeIndex" to ::executeIndexRegexScanRequestOnNormalizeIndex,
        "executeIndexGreaterThanScanRequestOnNormalizeIndex" to ::executeIndexGreaterThanScanRequestOnNormalizeIndex,
        "executeHistoricIndexGreaterThanScanRequestOnNormalizeIndex" to ::executeHistoricIndexGreaterThanScanRequestOnNormalizeIndex,
        "executeIndexOnlyNormalizesConfiguredPart" to ::executeIndexOnlyNormalizesConfiguredPart,
        "namedSearchPreservesExplicitPrimaryOrder" to ::namedSearchPreservesExplicitPrimaryOrder,
        "mixedSearchIncludesUnindexedRecords" to ::mixedSearchIncludesUnindexedRecords,
        "namedSearchConjunctionUsesIndependentTokens" to ::namedSearchConjunctionUsesIndependentTokens,
        "namedSearchUsesAllNestedSplitBoundaries" to ::namedSearchUsesAllNestedSplitBoundaries,
        "executeNamedAnyOfMatchesWithoutOrder" to ::executeNamedAnyOfMatchesWithoutOrder,
        "executeGetFlowTracksNamedMatchMembership" to ::executeGetFlowTracksNamedMatchMembership,
        "executeScanFlowTracksNamedMatchMembership" to ::executeScanFlowTracksNamedMatchMembership,
        "executeScanFlowTracksNamedPrefixMembership" to ::executeScanFlowTracksNamedPrefixMembership,
        "executeScanFlowTracksNamedRegexMembership" to ::executeScanFlowTracksNamedRegexMembership,
        "executeNamedAnyOfMultiTermMatchesWithoutOrder" to ::executeNamedAnyOfMultiTermMatchesWithoutOrder,
        "executeNamedAnyOfMatchesPrefixWithoutOrder" to ::executeNamedAnyOfMatchesPrefixWithoutOrder,
        "executeNamedAnyOfMultiTermMatchesPrefixWithoutOrder" to ::executeNamedAnyOfMultiTermMatchesPrefixWithoutOrder,
        "executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderNoFalsePositive" to ::executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderNoFalsePositive,
        "executeNamedAnyOfMultiTermMatchesPrefixWithAndWithoutOrder" to ::executeNamedAnyOfMultiTermMatchesPrefixWithAndWithoutOrder,
        "executeNamedAnyOfMultiTermMatchesWithoutOrderToVersion" to ::executeNamedAnyOfMultiTermMatchesWithoutOrderToVersion,
        "executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderToVersion" to ::executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderToVersion,
        "executeNamedAnyOfMultiTermMatchesPrefixWithAndWithoutOrderToVersion" to ::executeNamedAnyOfMultiTermMatchesPrefixWithAndWithoutOrderToVersion,
        "executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderToVersionSkipsDeletedSiblingToken" to ::executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderToVersionSkipsDeletedSiblingToken,
        "executeNamedAnyOfMatchesPrefixWithoutOrderToVersionIncludesSoftDeleted" to ::executeNamedAnyOfMatchesPrefixWithoutOrderToVersionIncludesSoftDeleted,
        "executeNamedAnyOfMatchesRegexWithoutOrder" to ::executeNamedAnyOfMatchesRegexWithoutOrder,
        "executePropertyEqualsDoesNotUseNamedAnyOfSearch" to ::executePropertyEqualsDoesNotUseNamedAnyOfSearch,
    )

    private val persons = arrayOf(
        CaseInsensitivePerson.create {
            firstName with "Jurriaan"
            surname with "Mous"
        },
        CaseInsensitivePerson.create {
            firstName with "Karel"
            surname with "Kastens"
        },
        CaseInsensitivePerson.create {
            firstName with "Ariël"
            surname with "kAstens"
        },
        CaseInsensitivePerson.create {
            firstName with "Ti"
            surname with "Tockle"
        },
        CaseInsensitivePerson.create {
            firstName with "José"
            surname with "García-López"
        },
        CaseInsensitivePerson.create {
            firstName with "Marie"
            surname with "van   der  Waals"
        },
        CaseInsensitivePerson.create {
            firstName with "Mila"
            surname with "Verhoeven"
        },
        CaseInsensitivePerson.create {
            firstName with "Mila"
            surname with "Rijnders"
        },
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            CaseInsensitivePerson.add(*persons)
        )
        addResponse.statuses.forEach { status ->
            assertStatusIs<AddSuccess<CaseInsensitivePerson>>(status).also {
                keys.add(it.key)
                if (initialVersion == null) {
                    initialVersion = it.version
                }
            }
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            CaseInsensitivePerson.delete(*keys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        keys.clear()
        initialVersion = null
    }

    private suspend fun executeIndexScanRequestOnNormalizeIndex() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                )
            )
        )

        expect(8) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![0].referenceStorageByteArray.bytes,
            startKey = byteArrayOf(),
            stopKey = byteArrayOf(),
        )) { scanResponse.dataFetchType }

        scanResponse.values[0].let {
            expect(persons[4]) { it.values }
            expect(keys[4]) { it.key }
        }
        scanResponse.values[1].let {
            expect(persons[2]) { it.values }
            expect(keys[2]) { it.key }
        }
        scanResponse.values[2].let {
            expect(persons[1]) { it.values }
            expect(keys[1]) { it.key }
        }
        scanResponse.values[3].let {
            expect(persons[0]) { it.values }
            expect(keys[0]) { it.key }
        }
        scanResponse.values[4].let {
            expect(persons[7]) { it.values }
            expect(keys[7]) { it.key }
        }
        scanResponse.values[5].let {
            expect(persons[3]) { it.values }
            expect(keys[3]) { it.key }
        }
        scanResponse.values[6].let {
            expect(persons[5]) { it.values }
            expect(keys[5]) { it.key }
        }
        scanResponse.values[7].let {
            expect(persons[6]) { it.values }
            expect(keys[6]) { it.key }
        }
    }

    private suspend fun executeIndexEqualsScanRequestOnNormalizeIndex() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Equals(
                    CaseInsensitivePerson.ref { surname } with "garcia lopez",
                ),
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                ),
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[4]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![0].referenceStorageByteArray.bytes,
            startKey = "00ff6700ff6100ff7200ff6300ff6900ff6100ff6c00ff6f00ff7000ff6500ff7a0000".hexToByteArray(),
            stopKey = "00ff6700ff6100ff7200ff6300ff6900ff6100ff6c00ff6f00ff7000ff6500ff7a0001".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeIndexPrefixScanRequestOnNormalizeIndex() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Prefix(
                    CaseInsensitivePerson.ref { surname } with "van der",
                ),
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                ),
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[5]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![0].referenceStorageByteArray.bytes,
            startKey = "00ff7600ff6100ff6e00ff6400ff6500ff72".hexToByteArray(),
            stopKey = "00ff7600ff6100ff6e00ff6400ff6500ff73".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeIndexRegexScanRequestOnNormalizeIndex() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = RegEx(
                    CaseInsensitivePerson.ref { surname } with Regex("^garcia.*$")
                ),
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                ),
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[4]) { scanResponse.values.first().values }
    }

    private suspend fun executeIndexGreaterThanScanRequestOnNormalizeIndex() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = GreaterThan(
                    CaseInsensitivePerson.ref { surname } with "garcia"
                ),
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                ),
            )
        )

        expect(8) { scanResponse.values.size }
        expect(persons[4]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![0].referenceStorageByteArray.bytes,
            startKey = "00ff6700ff6100ff7200ff6300ff6900ff610000".hexToByteArray(),
            stopKey = byteArrayOf(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeHistoricIndexGreaterThanScanRequestOnNormalizeIndex() {
        if (!dataStore.keepAllVersions) return

        val version = initialVersion ?: error("Missing initial version")
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = GreaterThan(
                    CaseInsensitivePerson.ref { surname } with "garcia"
                ),
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                ),
                toVersion = version
            )
        )

        expect(8) { scanResponse.values.size }
        expect(persons[4]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![0].referenceStorageByteArray.bytes,
            startKey = "00ff6700ff6100ff7200ff6300ff6900ff610000".hexToByteArray(),
            stopKey = byteArrayOf(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeIndexOnlyNormalizesConfiguredPart() {
        val normalizedSurname = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Equals(
                    CaseInsensitivePerson.ref { surname } with "garcia lopez",
                    CaseInsensitivePerson.ref { firstName } with "José",
                ),
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                ),
            )
        )

        expect(1) { normalizedSurname.values.size }
        expect(persons[4]) { normalizedSurname.values.first().values }

        val wrongFirstNameNormalization = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Equals(
                    CaseInsensitivePerson.ref { surname } with "garcia lopez",
                    CaseInsensitivePerson.ref { firstName } with "Jose",
                ),
                order = Orders(
                    CaseInsensitivePerson.ref { surname }.ascending(),
                    CaseInsensitivePerson.ref { firstName }.ascending()
                ),
            )
        )

        expect(0) { wrongFirstNameNormalization.values.size }
    }

    private suspend fun namedSearchPreservesExplicitPrimaryOrder() {
        fun page(cursor: ScanCursor? = null) = CaseInsensitivePerson.scan(
            cursor = cursor,
            where = MatchesRegEx("name" with Regex(".*")),
            order = Order.descending,
            allowTableScan = true,
            limit = 2u,
        )
        val sorted = keys.sortedDescending()
        val first = dataStore.execute(page())
        assertIs<FetchByTableScan>(first.dataFetchType)
        assertEquals(sorted.take(2), first.values.map { it.key })
        val next = dataStore.execute(page(assertNotNull(first.nextCursor)))
        assertEquals(sorted.drop(2).take(2), next.values.map { it.key })
    }

    private suspend fun mixedSearchIncludesUnindexedRecords() {
        val tokenless = CaseInsensitivePerson.create {
            firstName with "-"
            surname with "-"
        }
        val added = assertStatusIs<AddSuccess<CaseInsensitivePerson>>(dataStore.execute(CaseInsensitivePerson.add(tokenless)).statuses.single())
        keys.add(added.key)
        val result = dataStore.execute(CaseInsensitivePerson.scan(
            where = Or(Matches("name" with "garcia"), Equals(CaseInsensitivePerson.firstName.ref() with "-")),
            allowTableScan = true,
        ))
        assertEquals(setOf(keys[4], added.key), result.values.map { it.key }.toSet())
    }

    private suspend fun namedSearchConjunctionUsesIndependentTokens() {
        val exact = Matches("name" with "garcia")
        val prefix = MatchesPrefix("name" with "lop")
        val regex = MatchesRegEx("name" with Regex("jos[e]"))
        for (where in listOf(And(exact, regex), And(regex, prefix), And(prefix, exact, regex))) {
            val expected = dataStore.execute(CaseInsensitivePerson.get(*keys.toTypedArray(), where = where))
            assertEquals(listOf(keys[4]), expected.values.map { it.key })

            val indexed = dataStore.execute(CaseInsensitivePerson.scan(where = where))
            assertIs<FetchByIndexScan>(indexed.dataFetchType)
            assertEquals(expected.values, indexed.values)
        }
        val rejected = dataStore.execute(CaseInsensitivePerson.scan(
            where = And(exact, MatchesRegEx("name" with Regex("mil[a]"))),
        ))
        assertEquals(emptyList(), rejected.values)
    }

    private suspend fun namedSearchUsesAllNestedSplitBoundaries() {
        val rows = listOf("Jean-Luc", "Jean Luc", "Jean-Pierre").map { name ->
            CaseInsensitivePerson.create {
                firstName with name
                surname with "Example"
            }
        }
        val added = dataStore.execute(CaseInsensitivePerson.add(*rows.toTypedArray())).statuses.map {
            assertStatusIs<AddSuccess<CaseInsensitivePerson>>(it).key
        }
        keys.addAll(added)

        for (where in listOf(
            Matches("nestedName" with "Jean-Luc"),
            MatchesPrefix("nestedName" with "jean-lu"),
            MatchesRegEx("nestedName" with Regex("lu[c]")),
        )) {
            val primary = dataStore.execute(CaseInsensitivePerson.get(*added.toTypedArray(), where = where))
            assertEquals(added.take(2), primary.values.map { it.key })

            val indexed = dataStore.execute(CaseInsensitivePerson.scan(where = where))
            assertIs<FetchByIndexScan>(indexed.dataFetchType)
            assertEquals(primary.values.toSet(), indexed.values.toSet())
        }
    }

    private suspend fun executeNamedAnyOfMatchesWithoutOrder() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Matches(
                    "name" with "garcia"
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[4]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6700ff6100ff7200ff6300ff6900ff610000".hexToByteArray(),
            stopKey = "00ff6700ff6100ff7200ff6300ff6900ff610001".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeGetFlowTracksNamedMatchMembership() = updateListenerTester(
        dataStore,
        CaseInsensitivePerson.get(
            keys[0],
            where = Matches("name" with "smith")
        ),
        4
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
            assertEquals(emptyList(), values)
        }

        dataStore.execute(
            CaseInsensitivePerson.change(
                keys[0].change(Change(CaseInsensitivePerson.ref { surname } with "Smith"))
            )
        )
        assertIs<AdditionUpdate<*>>(responses[1].await()).apply {
            assertEquals(keys[0], key)
            assertEquals(0, insertionIndex)
        }

        dataStore.execute(
            CaseInsensitivePerson.change(
                keys[0].change(Change(CaseInsensitivePerson.ref { surname } with "Jones"))
            )
        )
        assertIs<RemovalUpdate<*>>(responses[2].await()).apply {
            assertEquals(keys[0], key)
            assertEquals(NotInRange, reason)
        }

        dataStore.execute(
            CaseInsensitivePerson.change(
                keys[0].change(Change(CaseInsensitivePerson.ref { surname } with "Smith"))
            )
        )
        assertIs<AdditionUpdate<*>>(responses[3].await()).apply {
            assertEquals(keys[0], key)
            assertEquals(0, insertionIndex)
        }
    }

    private suspend fun executeScanFlowTracksNamedMatchMembership() = executeNamedSearchFlowMembership(
        Matches("name" with "smith")
    )

    private suspend fun executeScanFlowTracksNamedPrefixMembership() = executeNamedSearchFlowMembership(
        MatchesPrefix("name" with "smi")
    )

    private suspend fun executeScanFlowTracksNamedRegexMembership() = executeNamedSearchFlowMembership(
        MatchesRegEx("name" with Regex("^smi.*$"))
    )

    private suspend fun executeNamedSearchFlowMembership(filter: maryk.core.query.filters.IsFilter) = updateListenerTester(
        dataStore,
        CaseInsensitivePerson.scan(where = filter),
        4
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
            assertEquals(emptyList(), values)
        }

        dataStore.execute(
            CaseInsensitivePerson.change(
                keys[0].change(Change(CaseInsensitivePerson.ref { surname } with "Smith"))
            )
        )
        assertIs<AdditionUpdate<*>>(responses[1].await()).apply {
            assertEquals(keys[0], key)
            assertEquals(0, insertionIndex)
        }

        dataStore.execute(
            CaseInsensitivePerson.change(
                keys[0].change(Change(CaseInsensitivePerson.ref { surname } with "Jones"))
            )
        )
        assertIs<RemovalUpdate<*>>(responses[2].await()).apply {
            assertEquals(keys[0], key)
            assertEquals(NotInRange, reason)
        }

        dataStore.execute(
            CaseInsensitivePerson.change(
                keys[0].change(Change(CaseInsensitivePerson.ref { surname } with "Smith"))
            )
        )
        assertIs<AdditionUpdate<*>>(responses[3].await()).apply {
            assertEquals(keys[0], key)
            assertEquals(0, insertionIndex)
        }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesWithoutOrder() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Matches(
                    "name" with "van der waals"
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[5]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff7600ff6100ff6e0000".hexToByteArray(),
            stopKey = "00ff7600ff6100ff6e0001".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMatchesPrefixWithoutOrder() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = MatchesPrefix(
                    "name" with "gar"
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[4]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6700ff6100ff72".hexToByteArray(),
            stopKey = "00ff6700ff6100ff73".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesPrefixWithoutOrder() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = MatchesPrefix(
                    "name" with "mila verh"
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[6]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6d00ff6900ff6c00ff61".hexToByteArray(),
            stopKey = "00ff6d00ff6900ff6c00ff62".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderNoFalsePositive() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = MatchesPrefix(
                    "name" with "mila rij verh"
                )
            )
        )

        expect(0) { scanResponse.values.size }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6d00ff6900ff6c00ff61".hexToByteArray(),
            stopKey = "00ff6d00ff6900ff6c00ff62".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesPrefixWithAndWithoutOrder() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = And(
                    MatchesPrefix(
                        "name" with "mila verh"
                    ),
                    Equals(
                        CaseInsensitivePerson.ref { firstName } with "Mila"
                    )
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[6]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6d00ff6900ff6c00ff61".hexToByteArray(),
            stopKey = "00ff6d00ff6900ff6c00ff62".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesWithoutOrderToVersion() {
        if (!dataStore.keepAllVersions) return

        val version = initialVersion ?: error("Missing initial version")
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Matches(
                    "name" with "van der waals"
                ),
                toVersion = version
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[5]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff7600ff6100ff6e0000".hexToByteArray(),
            stopKey = "00ff7600ff6100ff6e0001".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderToVersion() {
        if (!dataStore.keepAllVersions) return

        val version = initialVersion ?: error("Missing initial version")
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = MatchesPrefix(
                    "name" with "mila verh"
                ),
                toVersion = version
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[6]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6d00ff6900ff6c00ff61".hexToByteArray(),
            stopKey = "00ff6d00ff6900ff6c00ff62".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesPrefixWithAndWithoutOrderToVersion() {
        if (!dataStore.keepAllVersions) return

        val version = initialVersion ?: error("Missing initial version")
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = And(
                    MatchesPrefix(
                        "name" with "mila verh"
                    ),
                    Equals(
                        CaseInsensitivePerson.ref { firstName } with "Mila"
                    )
                ),
                toVersion = version
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[6]) { scanResponse.values.first().values }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6d00ff6900ff6c00ff61".hexToByteArray(),
            stopKey = "00ff6d00ff6900ff6c00ff62".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMultiTermMatchesPrefixWithoutOrderToVersionSkipsDeletedSiblingToken() {
        if (!dataStore.keepAllVersions) return

        dataStore.execute(
            CaseInsensitivePerson.change(
                keys[6].change(
                    Change(
                        CaseInsensitivePerson.ref { surname } with "Verhoeven Vermeer"
                    )
                )
            )
        ).statuses.first().also {
            assertStatusIs<ChangeSuccess<CaseInsensitivePerson>>(it)
        }

        val latestVersion = dataStore.execute(
            CaseInsensitivePerson.change(
                keys[6].change(
                    Change(
                        CaseInsensitivePerson.ref { surname } with "Vermeer"
                    )
                )
            )
        ).statuses.first().let {
            assertStatusIs<ChangeSuccess<CaseInsensitivePerson>>(it).version
        }

        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = MatchesPrefix(
                    "name" with "mila ver"
                ),
                toVersion = latestVersion
            )
        )

        expect(1) { scanResponse.values.size }
        expect(
            CaseInsensitivePerson.create {
                firstName with "Mila"
                surname with "Vermeer"
            }
        ) { scanResponse.values.first().values }
        expect(keys[6]) { scanResponse.values.first().key }
        expect(FetchByIndexScan(
            direction = Direction.ASC,
            index = CaseInsensitivePerson.Meta.indexes!![1].referenceStorageByteArray.bytes,
            startKey = "00ff6d00ff6900ff6c00ff61".hexToByteArray(),
            stopKey = "00ff6d00ff6900ff6c00ff62".hexToByteArray(),
        )) { scanResponse.dataFetchType }
    }

    private suspend fun executeNamedAnyOfMatchesPrefixWithoutOrderToVersionIncludesSoftDeleted() {
        if (!dataStore.keepAllVersions) return

        val deleteVersion = dataStore.execute(
            CaseInsensitivePerson.delete(keys[6], hardDelete = false)
        ).statuses.first().let {
            assertStatusIs<DeleteSuccess<CaseInsensitivePerson>>(it).version
        }

        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = MatchesPrefix(
                    "name" with "mila verh"
                ),
                toVersion = deleteVersion,
                filterSoftDeleted = false,
                allowTableScan = true
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[6]) { scanResponse.values.first().values }
        expect(keys[6]) { scanResponse.values.first().key }
        assertIs<FetchByTableScan>(scanResponse.dataFetchType)
    }

    private suspend fun executeNamedAnyOfMatchesRegexWithoutOrder() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = MatchesRegEx(
                    "name" with Regex("^gar.*$")
                )
            )
        )

        expect(1) { scanResponse.values.size }
        expect(persons[4]) { scanResponse.values.first().values }
    }

    private suspend fun executePropertyEqualsDoesNotUseNamedAnyOfSearch() {
        val scanResponse = dataStore.execute(
            CaseInsensitivePerson.scan(
                where = Equals(
                    CaseInsensitivePerson.ref { surname } with "garcia",
                ),
                allowTableScan = true
            )
        )

        expect(0) { scanResponse.values.size }
    }
}
