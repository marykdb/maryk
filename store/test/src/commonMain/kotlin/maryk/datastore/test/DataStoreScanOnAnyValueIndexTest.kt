package maryk.datastore.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import maryk.core.models.IsRootDataModel
import maryk.core.properties.types.Key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.change
import maryk.core.query.filters.And
import maryk.core.query.filters.Equals
import maryk.core.query.orders.IsOrder
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.pairs.with
import maryk.core.query.requests.ScanCursor
import maryk.core.query.requests.AtomicRequest
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdateHistory
import maryk.core.query.requests.getUpdates
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.ChangeResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SecondaryIndexMaintenance
import maryk.datastore.shared.executeAtomic
import maryk.test.models.AnyValueIncMapIndexModel
import maryk.test.models.AnyValueMapIndexModel
import maryk.test.models.AnyValueSetIndexModel
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.expect

class DataStoreScanOnAnyValueIndexTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val mapKeys = mutableListOf<Key<AnyValueMapIndexModel>>()
    private val incMapKeys = mutableListOf<Key<AnyValueIncMapIndexModel>>()
    private val setKeys = mutableListOf<Key<AnyValueSetIndexModel>>()

    override val allTests = mapOf(
        "crossModelAtomicWritesKeepCollectionIndexReplayComplete" to ::crossModelAtomicWritesKeepCollectionIndexReplayComplete,
        "executeScanOnMapRefToAnyIndexRequest" to ::executeScanOnMapRefToAnyIndexRequest,
        "executeScanOnIncMapRefToAnyIndexRequest" to ::executeScanOnIncMapRefToAnyIndexRequest,
        "executeScanOnSetRefToAnyIndexRequest" to ::executeScanOnSetRefToAnyIndexRequest,
        "executeFilterOnMapRefToAnyIndexRequest" to ::executeFilterOnMapRefToAnyIndexRequest,
        "executeFilterOnIncMapRefToAnyIndexRequest" to ::executeFilterOnIncMapRefToAnyIndexRequest,
        "executeFilterOnSetRefToAnyIndexRequest" to ::executeFilterOnSetRefToAnyIndexRequest,
        "executeInitialAddIndexesAllMapKeys" to ::executeInitialAddIndexesAllMapKeys,
        "executeInitialAddIndexesAllSetValues" to ::executeInitialAddIndexesAllSetValues,
        "executeScanOnSetRefToAnyIndexRequestDoesNotDuplicateMultiValueObject" to ::executeScanOnSetRefToAnyIndexRequestDoesNotDuplicateMultiValueObject,
        "executeCursorPagingOnAnyValueIndexDoesNotDuplicateMultiValueObject" to ::executeCursorPagingOnAnyValueIndexDoesNotDuplicateMultiValueObject,
        "executeCursorPagingWithWildcardEquals" to ::executeCursorPagingWithWildcardEquals,
        "wildcardConjunctionMatchesDifferentCollectionMembers" to ::wildcardConjunctionMatchesDifferentCollectionMembers,
        "executeDescendingCursorPagingOnAnyValueIndexDoesNotDuplicateMultiValueObject" to ::executeDescendingCursorPagingOnAnyValueIndexDoesNotDuplicateMultiValueObject,
        "historicCursorPagingKeepsEveryRecordOnce" to ::historicCursorPagingKeepsEveryRecordOnce,
        "paginatedMultiEntryPlanMatchesPrimary" to { assertPaginatedMultiEntryPlanMatchesPrimary(dataStore) },
        "executeOrderedScanOnAnyValueIndexUsesMatchedStartKey" to ::executeOrderedScanOnAnyValueIndexUsesMatchedStartKey,
        "executeFilteredOrderedScanKeepsBoundaryWhenStartKeyDoesNotMatchFilter" to ::executeFilteredOrderedScanKeepsBoundaryWhenStartKeyDoesNotMatchFilter,
        "executeOrderedScanUpdatesUsesMatchedAnyValueSortingKey" to ::executeOrderedScanUpdatesUsesMatchedAnyValueSortingKey,
        "executeOrderedScanFlowUsesVisibleAnyValuePastStartBoundary" to ::executeOrderedScanFlowUsesVisibleAnyValuePastStartBoundary,
        "executeOrderedScanUpdatesFlowUsesVisibleAnyValuePastStartBoundary" to ::executeOrderedScanUpdatesFlowUsesVisibleAnyValuePastStartBoundary,
        "executeOrderedScanFlowUpdatesSortedValueWhenPositionStaysSame" to ::executeOrderedScanFlowUpdatesSortedValueWhenPositionStaysSame,
        "executeOrderedScanFlowReportsSelectedAnyValueDeletion" to ::executeOrderedScanFlowReportsSelectedAnyValueDeletion,
        "executeChangeUpdatesMapRefToAnyIndexRequest" to ::executeChangeUpdatesMapRefToAnyIndexRequest,
        "executeChangeUpdatesIncMapRefToAnyIndexRequest" to ::executeChangeUpdatesIncMapRefToAnyIndexRequest,
        "executeChangeUpdatesSetRefToAnyIndexRequest" to ::executeChangeUpdatesSetRefToAnyIndexRequest,
        "secondaryIndexMatchesPrimaryThroughVisibilityAndKeyReuse" to { assertSecondaryIndexMutationAgreement(dataStore) },
    )

    private val mapObjects = arrayOf(
        AnyValueMapIndexModel.create {
            name with "a"
            mapValues with mapOf("k1" to "m3")
        },
        AnyValueMapIndexModel.create {
            name with "b"
            mapValues with mapOf("k2" to "m1")
        },
        AnyValueMapIndexModel.create {
            name with "c"
            mapValues with mapOf("k3" to "m2")
        },
    )

    private val incMapObjects = arrayOf(
        AnyValueIncMapIndexModel.create {
            name with "a"
            incMapValues with mapOf(2u to "i2")
        },
        AnyValueIncMapIndexModel.create {
            name with "b"
            incMapValues with mapOf(3u to "i3")
        },
        AnyValueIncMapIndexModel.create {
            name with "c"
            incMapValues with mapOf(1u to "i1")
        },
    )

    private val setObjects = arrayOf(
        AnyValueSetIndexModel.create {
            name with "a"
            setValues with setOf("s3")
        },
        AnyValueSetIndexModel.create {
            name with "b"
            setValues with setOf("s1")
        },
        AnyValueSetIndexModel.create {
            name with "c"
            setValues with setOf("s2")
        },
    )

    private suspend fun crossModelAtomicWritesKeepCollectionIndexReplayComplete() {
        val mapModel = AnyValueMapIndexModel
        val setModel = AnyValueSetIndexModel
        val mapOrder = mapModel.ref { mapValues.anyKey() }.ascending()
        val setOrder = setModel.ref { setValues.any() }.descending()
        val maps = dataStore.execute(mapModel.get(*mapKeys.toTypedArray())).values.associateBy { it.key }.toMutableMap()
        val sets = dataStore.execute(setModel.get(*setKeys.toTypedArray())).values.associateBy { it.key }.toMutableMap()
        assertEquals(mapKeys.toSet(), maps.keys)
        assertEquals(setKeys.toSet(), sets.keys)
        val random = Random(741)
        val requestPrefix = "collection-replay-${mapKeys.first()}"

        suspend fun <DM : IsRootDataModel> verify(
            model: DM,
            order: IsOrder,
            expected: List<ValuesWithMetaData<DM>>,
            cached: List<ValuesWithMetaData<DM>>,
            fromVersion: ULong,
            step: Int,
        ): List<ValuesWithMetaData<DM>> {
            val scan = dataStore.execute(model.scan(order = order))
            assertIs<FetchByIndexScan>(scan.dataFetchType)
            assertEquals(expected, scan.values, "collection scan at step $step")
            val response = dataStore.execute(model.scanUpdates(
                order = order, orderedKeys = cached.map { it.key }, fromVersion = fromVersion,
            ))
            return processUpdateResponse(response, cached).also {
                assertEquals(expected, it, "collection replay at step $step")
            }
        }

        fun orderedMaps() = maps.values.sortedBy { it.values { mapValues }!!.keys.min() }
        fun orderedSets() = sets.values.sortedByDescending { it.values { setValues }!!.max() }

        var mapCache = verify(mapModel, mapOrder, orderedMaps(), emptyList(), 0uL, 0)
        var setCache = verify(setModel, setOrder, orderedSets(), emptyList(), 0uL, 0)
        var checkpoint = maxOf(maps.values.maxOf { it.lastVersion }, sets.values.maxOf { it.lastVersion })
        repeat(24) { step ->
            val mapIndex = random.nextInt(mapKeys.size)
            val setIndex = random.nextInt(setKeys.size)
            val oldMap = maps.getValue(mapKeys[mapIndex])
            val oldSet = sets.getValue(setKeys[setIndex])
            val replacementMap = mapOf("a-$step-$mapIndex" to "low", "z-$step-$mapIndex" to "high")
            val replacementSet = setOf("a-$step-$setIndex", "z-$step-$setIndex")
            val mapChange = Change(mapModel.ref { mapValues } with replacementMap)
            val setChange = Change(setModel.ref { setValues } with replacementSet)
            val result = dataStore.executeAtomic(AtomicRequest(
                "$requestPrefix-$step",
                mapModel.change(oldMap.key.change(mapChange, lastVersion = oldMap.lastVersion)),
                setModel.change(oldSet.key.change(setChange, lastVersion = oldSet.lastVersion)),
            ))
            assertEquals(AtomicStatus.Committed, result.status)
            val version = assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(result.responses[0]).statuses.single()).version
            assertEquals(version, assertIs<ChangeSuccess<*>>(assertIs<ChangeResponse<*>>(result.responses[1]).statuses.single()).version)
            maps[oldMap.key] = oldMap.copy(values = oldMap.values.copy { mapValues with replacementMap }, lastVersion = version)
            sets[oldSet.key] = oldSet.copy(values = oldSet.values.copy { setValues with replacementSet }, lastVersion = version)
            assertEquals(maps.getValue(oldMap.key), dataStore.execute(mapModel.get(oldMap.key)).values.single())
            assertEquals(sets.getValue(oldSet.key), dataStore.execute(setModel.get(oldSet.key)).values.single())
            val mapPoint = dataStore.execute(mapModel.getUpdates(oldMap.key, fromVersion = version))
            val setPoint = dataStore.execute(setModel.getUpdates(oldSet.key, fromVersion = version))
            assertEquals(listOf(maps.getValue(oldMap.key)), processUpdateResponse(mapPoint, listOf(oldMap)),
                "point map replay at step $step")
            assertEquals(listOf(sets.getValue(oldSet.key)), processUpdateResponse(setPoint, listOf(oldSet)),
                "point set replay at step $step")
            if (dataStore.keepAllVersions) {
                val mapDelta = dataStore.execute(mapModel.getChanges(oldMap.key, fromVersion = version)).changes.single()
                val setDelta = dataStore.execute(setModel.getChanges(oldSet.key, fromVersion = version)).changes.single()
                assertEquals(oldMap.key, mapDelta.key)
                assertEquals(oldSet.key, setDelta.key)
                assertEquals(maps.getValue(oldMap.key).values, oldMap.values.change(mapDelta.changes.single().changes))
                assertEquals(sets.getValue(oldSet.key).values, oldSet.values.change(setDelta.changes.single().changes))
            }
            if (dataStore.keepAllVersions && dataStore.keepUpdateHistoryIndex) {
                val mapHistory = dataStore.execute(mapModel.getUpdateHistory(oldMap.key, fromVersion = version)).updates.single()
                val setHistory = dataStore.execute(setModel.getUpdateHistory(oldSet.key, fromVersion = version)).updates.single()
                assertEquals(version, mapHistory.version)
                assertEquals(version, setHistory.version)
                val mapUpdate = assertIs<ChangeUpdate<AnyValueMapIndexModel>>(mapHistory)
                val setUpdate = assertIs<ChangeUpdate<AnyValueSetIndexModel>>(setHistory)
                assertEquals(oldMap.key, mapUpdate.key)
                assertEquals(oldSet.key, setUpdate.key)
                assertEquals(maps.getValue(oldMap.key).values, oldMap.values.change(mapUpdate.changes))
                assertEquals(sets.getValue(oldSet.key).values, oldSet.values.change(setUpdate.changes))
            }
            val partialMaps = mapCache.filterIndexed { index, _ -> (step + index) % 4 != 0 }
            val partialSets = setCache.filterIndexed { index, _ -> (step + index) % 5 != 0 }
            mapCache = verify(mapModel, mapOrder, orderedMaps(), partialMaps, checkpoint + 1uL, step + 1)
            setCache = verify(setModel, setOrder, orderedSets(), partialSets, checkpoint + 1uL, step + 1)
            checkpoint = version
        }
        (dataStore as? SecondaryIndexMaintenance)?.let { maintenance ->
            for (model in listOf(mapModel, setModel)) {
                val report = maintenance.verifySecondaryIndexes(dataStore.dataModelIdsByString.getValue(model.Meta.name))
                assertEquals(true, report.isComplete, "${model.Meta.name}: $report")
            }
        }
    }

    override suspend fun initData() {
        dataStore.execute(AnyValueMapIndexModel.add(*mapObjects)).statuses.forEach { status ->
            mapKeys.add(assertStatusIs<AddSuccess<AnyValueMapIndexModel>>(status).key)
        }
        dataStore.execute(AnyValueIncMapIndexModel.add(*incMapObjects)).statuses.forEach { status ->
            incMapKeys.add(assertStatusIs<AddSuccess<AnyValueIncMapIndexModel>>(status).key)
        }
        dataStore.execute(AnyValueSetIndexModel.add(*setObjects)).statuses.forEach { status ->
            setKeys.add(assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(status).key)
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            AnyValueMapIndexModel.delete(*mapKeys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        dataStore.execute(
            AnyValueIncMapIndexModel.delete(*incMapKeys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        dataStore.execute(
            AnyValueSetIndexModel.delete(*setKeys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        mapKeys.clear()
        incMapKeys.clear()
        setKeys.clear()
    }

    private suspend fun executeCursorPagingWithWildcardEquals() {
        val reference = AnyValueSetIndexModel.ref { setValues.any() }
        val filter = Equals(reference with "s2")
        val order = reference.ascending()
        val page = dataStore.execute(AnyValueSetIndexModel.scan(where = filter, order = order, limit = 1u))
        assertEquals(listOf(setKeys[2]), page.values.map { it.key })
        val cursor = assertNotNull(page.nextCursor)
        val next = dataStore.execute(AnyValueSetIndexModel.scan(where = filter, order = order, cursor = cursor, limit = 1u))
        assertEquals(emptyList(), next.values)
    }

    private suspend fun wildcardConjunctionMatchesDifferentCollectionMembers() {
        val sets = AnyValueSetIndexModel
        val setMember = sets.ref { setValues.any() }
        val changed = dataStore.execute(sets.change(*setKeys.take(2).map { key ->
            key.change(Change(sets.ref { setValues } with setOf("s2", "s3")))
        }.toTypedArray())).statuses.map { assertStatusIs<ChangeSuccess<AnyValueSetIndexModel>>(it) }

        suspend fun checkSetPages(toVersion: ULong?) {
            val first = setMember with "s2"
            val second = setMember with "s3"
            for (filter in listOf(And(Equals(first), Equals(second)), Equals(second, first))) {
                val expected = dataStore.execute(sets.get(*setKeys.toTypedArray(), where = filter, toVersion = toVersion))
                    .values.sortedBy { it.key }
                assertEquals(setKeys.take(2).sorted(), expected.map { it.key })
                val page = dataStore.execute(sets.scan(where = filter, order = setMember.ascending(), toVersion = toVersion, limit = 1u))
                assertIs<FetchByIndexScan>(page.dataFetchType)
                assertEquals(expected.take(1), page.values)
                val next = dataStore.execute(sets.scan(where = filter, order = setMember.ascending(),
                    cursor = assertNotNull(page.nextCursor), toVersion = toVersion, limit = 1u))
                assertEquals(expected.drop(1), next.values)
            }
        }
        checkSetPages(null)
        if (dataStore.keepAllVersions) {
            dataStore.execute(sets.change(setKeys.first().change(Change(sets.ref { setValues } with setOf("s2")))))
                .statuses.single().let { assertStatusIs<ChangeSuccess<AnyValueSetIndexModel>>(it) }
            checkSetPages(changed.maxOf { it.version })
        }

        val maps = AnyValueMapIndexModel
        val mapKey = maps.ref { mapValues.anyKey() }
        dataStore.execute(maps.change(mapKeys.first().change(Change(maps.ref { mapValues } with mapOf("k1" to "m3", "k2" to "m2")))))
            .statuses.single().let { assertStatusIs<ChangeSuccess<AnyValueMapIndexModel>>(it) }
        val filter = And(Equals(mapKey with "k2"), Equals(mapKey with "k1"))
        val expected = dataStore.execute(maps.get(*mapKeys.toTypedArray(), where = filter)).values
        assertEquals(listOf(mapKeys.first()), expected.map { it.key })
        val indexed = dataStore.execute(maps.scan(where = filter, order = mapKey.ascending()))
        assertIs<FetchByIndexScan>(indexed.dataFetchType)
        assertEquals(expected, indexed.values)
    }

    private suspend fun executeScanOnMapRefToAnyIndexRequest() {
        val scanResponse = dataStore.execute(
            AnyValueMapIndexModel.scan(
                order = AnyValueMapIndexModel.ref { mapValues.anyKey() }.ascending()
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("a", "b", "c")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeScanOnIncMapRefToAnyIndexRequest() {
        val scanResponse = dataStore.execute(
            AnyValueIncMapIndexModel.scan(
                order = AnyValueIncMapIndexModel.ref { incMapValues.anyKey() }.descending()
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("c", "a", "b")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeScanOnSetRefToAnyIndexRequest() {
        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scan(
                order = AnyValueSetIndexModel.ref { setValues.any() }.ascending()
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("b", "c", "a")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeFilterOnMapRefToAnyIndexRequest() {
        val scanResponse = dataStore.execute(
            AnyValueMapIndexModel.scan(
                where = Equals(
                    AnyValueMapIndexModel.ref { mapValues.anyKey() } with "k3"
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("c")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeFilterOnIncMapRefToAnyIndexRequest() {
        val scanResponse = dataStore.execute(
            AnyValueIncMapIndexModel.scan(
                where = Equals(
                    AnyValueIncMapIndexModel.ref { incMapValues.anyKey() } with 2u
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("a")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeFilterOnSetRefToAnyIndexRequest() {
        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scan(
                where = Equals(
                    AnyValueSetIndexModel.ref { setValues.any() } with "s2"
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("c")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeInitialAddIndexesAllMapKeys() {
        val status = dataStore.execute(
            AnyValueMapIndexModel.add(
                AnyValueMapIndexModel.create {
                    name with "d"
                    mapValues with mapOf(
                        "k4" to "m4",
                        "k0" to "m0"
                    )
                }
            )
        ).statuses.single()
        mapKeys += assertStatusIs<AddSuccess<AnyValueMapIndexModel>>(status).key

        val scanResponse = dataStore.execute(
            AnyValueMapIndexModel.scan(
                where = Equals(
                    AnyValueMapIndexModel.ref { mapValues.anyKey() } with "k0"
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("d")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeInitialAddIndexesAllSetValues() {
        val status = dataStore.execute(
            AnyValueSetIndexModel.add(
                AnyValueSetIndexModel.create {
                    name with "d"
                    setValues with setOf("s4", "s0")
                }
            )
        ).statuses.single()
        setKeys += assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(status).key

        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scan(
                where = Equals(
                    AnyValueSetIndexModel.ref { setValues.any() } with "s0"
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("d")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeScanOnSetRefToAnyIndexRequestDoesNotDuplicateMultiValueObject() {
        val status = dataStore.execute(
            AnyValueSetIndexModel.add(
                AnyValueSetIndexModel.create {
                    name with "d"
                    setValues with setOf("s4", "s0")
                }
            )
        ).statuses.single()
        setKeys += assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(status).key

        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scan(
                order = AnyValueSetIndexModel.ref { setValues.any() }.ascending()
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("d", "b", "c", "a")) {
            scanResponse.values.map { it.values { name } }
        }
    }

    private suspend fun historicCursorPagingKeepsEveryRecordOnce() {
        if (!dataStore.keepAllVersions) return
        val model = AnyValueSetIndexModel
        val added = assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(dataStore.execute(model.add(model.create {
            name with "d"
            setValues with setOf("s0", "s4")
        })).statuses.single())
        setKeys += added.key

        assertStatusIs<ChangeSuccess<AnyValueSetIndexModel>>(dataStore.execute(model.change(
            setKeys[2].change(SetChange(model.ref { setValues }.change(addValues = setOf("s-1", "s9")))),
        )).statuses.single())

        val reference = model.ref { setValues.any() }
        val afterMatchedEntry = dataStore.execute(model.scan(
            order = reference.ascending(), where = Equals(reference with "s4"),
            startKey = added.key, includeStart = false, toVersion = added.version,
        ))
        expect(emptyList()) { afterMatchedEntry.values }

        for ((order, expected) in listOf(
            reference.ascending() to listOf("d", "b", "c", "a"),
            reference.descending() to listOf("d", "a", "c", "b"),
        )) {
            var cursor: ScanCursor? = null
            val names = mutableListOf<String>()
            for (pageIndex in 0..expected.size) {
                val page = dataStore.execute(model.scan(order = order, toVersion = added.version, cursor = cursor, limit = 1u))
                names += page.values.map { requireNotNull(it.values { name }) }
                cursor = page.nextCursor
                if (cursor == null) break
            }
            expect(expected) { names }
            expect(null) { cursor }
        }
    }

    private suspend fun executeCursorPagingOnAnyValueIndexDoesNotDuplicateMultiValueObject() {
        val status = dataStore.execute(
            AnyValueSetIndexModel.add(
                AnyValueSetIndexModel.create {
                    name with "d"
                    setValues with setOf("s4", "s0")
                }
            )
        ).statuses.single()
        setKeys += assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(status).key

        val names = mutableListOf<String>()
        var cursor: ScanCursor? = null
        do {
            val page = dataStore.execute(
                AnyValueSetIndexModel.scan(
                    order = AnyValueSetIndexModel.ref { setValues.any() }.ascending(),
                    cursor = cursor,
                    limit = 1u,
                )
            )
            names += page.values.map { requireNotNull(it.values { name }) }
            cursor = page.nextCursor
        } while (cursor != null)

        expect(listOf("d", "b", "c", "a")) { names }
    }

    private suspend fun executeDescendingCursorPagingOnAnyValueIndexDoesNotDuplicateMultiValueObject() {
        val status = dataStore.execute(
            AnyValueSetIndexModel.add(
                AnyValueSetIndexModel.create {
                    name with "d"
                    setValues with setOf("s4", "s0")
                }
            )
        ).statuses.single()
        setKeys += assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(status).key

        val names = mutableListOf<String>()
        var cursor: ScanCursor? = null
        do {
            val page = dataStore.execute(
                AnyValueSetIndexModel.scan(
                    order = AnyValueSetIndexModel.ref { setValues.any() }.descending(),
                    cursor = cursor,
                    limit = 1u,
                )
            )
            names += page.values.map { requireNotNull(it.values { name }) }
            cursor = page.nextCursor
        } while (cursor != null)

        expect(listOf("d", "a", "c", "b")) { names }
    }

    private suspend fun executeOrderedScanOnAnyValueIndexUsesMatchedStartKey() {
        val addedObject = AnyValueSetIndexModel.create {
            name with "d"
            setValues with setOf("s4", "s0")
        }
        val addedKey = assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(
            dataStore.execute(AnyValueSetIndexModel.add(addedObject)).statuses.single()
        ).key
        setKeys += addedKey

        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scan(
                order = AnyValueSetIndexModel.ref { setValues.any() }.ascending(),
                startKey = addedKey,
                includeStart = false
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("b", "c", "a", "d")) {
            scanResponse.values.map { it.values { name } }
        }
    }

    private suspend fun executeFilteredOrderedScanKeepsBoundaryWhenStartKeyDoesNotMatchFilter() {
        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scan(
                where = Equals(
                    AnyValueSetIndexModel.ref { setValues.any() } with "s2"
                ),
                order = AnyValueSetIndexModel.ref { setValues.any() }.ascending(),
                startKey = setKeys.first(),
                includeStart = false
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("c")) {
            scanResponse.values.map { it.values { name } }
        }
    }

    private suspend fun executeOrderedScanUpdatesUsesMatchedAnyValueSortingKey() {
        val addedObject = AnyValueSetIndexModel.create {
            name with "e"
            setValues with setOf("s4", "s0")
        }
        val addedKey = assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(
            dataStore.execute(AnyValueSetIndexModel.add(addedObject)).statuses.single()
        ).key
        setKeys += addedKey

        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scanUpdates(
                order = AnyValueSetIndexModel.ref { setValues.any() }.ascending(),
                limit = 1u
            )
        )

        assertIs<OrderedKeysUpdate<AnyValueSetIndexModel>>(scanResponse.updates.first()).apply {
            expect(listOf(addedKey)) { keys }

            val actualSortingKey = assertNotNull(sortingKeys).single().bytes
            val expectedSortingKey = AnyValueSetIndexModel.ref { setValues.any() }
                .toStorageByteArraysForIndex(addedObject, addedKey.bytes)
                .minBy { it.toHexString() }

            expect(expectedSortingKey.toHexString()) { actualSortingKey.toHexString() }
        }
    }

    private suspend fun executeOrderedScanFlowUsesVisibleAnyValuePastStartBoundary() {
        val startKey = setKeys.first()

        updateListenerTester(
            dataStore = dataStore,
            request = AnyValueSetIndexModel.scan(
                order = AnyValueSetIndexModel.ref { setValues.any() }.ascending(),
                startKey = startKey,
                includeStart = false
            ),
            responseCount = 2
        ) { responses ->
            assertIs<InitialValuesUpdate<AnyValueSetIndexModel>>(responses[0].await()).apply {
                expect(emptyList()) { values.map { it.key } }
            }

            val addedKey = assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(
                dataStore.execute(
                    AnyValueSetIndexModel.add(
                        AnyValueSetIndexModel.create {
                            name with "d"
                            setValues with setOf("s0", "s4")
                        }
                    )
                ).statuses.single()
            ).key
            setKeys += addedKey

            assertIs<AdditionUpdate<AnyValueSetIndexModel>>(responses[1].await()).apply {
                expect(addedKey) { key }
                expect("d") { values { name } }
                expect(0) { insertionIndex }
            }
        }
    }

    private suspend fun executeOrderedScanUpdatesFlowUsesVisibleAnyValuePastStartBoundary() {
        val startKey = setKeys.first()

        updateListenerTester(
            dataStore = dataStore,
            request = AnyValueSetIndexModel.scanUpdates(
                order = AnyValueSetIndexModel.ref { setValues.any() }.ascending(),
                startKey = startKey,
                includeStart = false
            ),
            responseCount = 2
        ) { responses ->
            assertIs<OrderedKeysUpdate<AnyValueSetIndexModel>>(responses[0].await()).apply {
                expect(emptyList()) { keys }
            }

            val addedKey = assertStatusIs<AddSuccess<AnyValueSetIndexModel>>(
                dataStore.execute(
                    AnyValueSetIndexModel.add(
                        AnyValueSetIndexModel.create {
                            name with "e"
                            setValues with setOf("s0", "s4")
                        }
                    )
                ).statuses.single()
            ).key
            setKeys += addedKey

            assertIs<AdditionUpdate<AnyValueSetIndexModel>>(responses[1].await()).apply {
                expect(addedKey) { key }
                expect("e") { values { name } }
                expect(0) { insertionIndex }
            }
        }
    }

    private suspend fun executeOrderedScanFlowUpdatesSortedValueWhenPositionStaysSame() = coroutineScope {
        val responses = Channel<IsUpdateResponse<AnyValueMapIndexModel>>(8)
        val listenJob = launch {
            dataStore.executeFlow(
                AnyValueMapIndexModel.scan(
                    order = AnyValueMapIndexModel.ref { mapValues.anyKey() }.ascending(),
                    limit = 2u
                )
            ).collect {
                responses.send(it)
            }
        }

        suspend fun receiveRealTimeResponse() = withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5000) { responses.receive() }
        }

        try {
            assertIs<InitialValuesUpdate<AnyValueMapIndexModel>>(receiveRealTimeResponse()).apply {
                expect(listOf(mapKeys[0], mapKeys[1])) { values.map { it.key } }
            }

            dataStore.execute(
                AnyValueMapIndexModel.change(
                    mapKeys[1].change(
                        Change(
                            AnyValueMapIndexModel.ref { mapValues at "k2x" } with "m1"
                        )
                    )
                )
            ).statuses.forEach {
                assertStatusIs<ChangeSuccess<AnyValueMapIndexModel>>(it)
            }

            // Observe each revision before committing the next one. This test
            // checks unchanged-position deltas; delayed snapshot coalescing has
            // separate full-image coverage in LaggedSnapshotFlowConformance.
            val changeUpdates = mutableListOf(
                assertIs<ChangeUpdate<AnyValueMapIndexModel>>(receiveRealTimeResponse())
            )

            dataStore.execute(
                AnyValueMapIndexModel.change(
                    mapKeys[1].change(
                        Change(
                            AnyValueMapIndexModel.ref { mapValues at "k2" } with null
                        )
                    )
                )
            ).statuses.forEach {
                assertStatusIs<ChangeSuccess<AnyValueMapIndexModel>>(it)
            }

            changeUpdates += assertIs<ChangeUpdate<AnyValueMapIndexModel>>(receiveRealTimeResponse())

            expect(true) {
                changeUpdates.any {
                    it.key == mapKeys[1] &&
                        it.index == 1 &&
                        it.changes.any { change -> change is IndexChange }
                }
            }

            val addedKey = assertStatusIs<AddSuccess<AnyValueMapIndexModel>>(
                dataStore.execute(
                    AnyValueMapIndexModel.add(
                        AnyValueMapIndexModel.create {
                            name with "f"
                            mapValues with mapOf("k2w" to "m4")
                        }
                    )
                ).statuses.single()
            ).key
            mapKeys += addedKey

            val firstUpdateAfterAdd = receiveRealTimeResponse()
            val secondUpdateAfterAdd = receiveRealTimeResponse()
            val updatesAfterAdd = listOf(firstUpdateAfterAdd, secondUpdateAfterAdd)

            assertIs<AdditionUpdate<AnyValueMapIndexModel>>(updatesAfterAdd.first { it is AdditionUpdate<*> }).apply {
                expect(addedKey) { key }
                expect("f") { values { name } }
                expect(1) { insertionIndex }
            }

            assertIs<RemovalUpdate<AnyValueMapIndexModel>>(updatesAfterAdd.first { it is RemovalUpdate<*> }).apply {
                expect(mapKeys[1]) { key }
                expect(NotInRange) { reason }
            }
        } finally {
            dataStore.closeAllListeners()
            listenJob.cancelAndJoin()
        }
    }

    private suspend fun executeOrderedScanFlowReportsSelectedAnyValueDeletion() {
        dataStore.execute(
            AnyValueMapIndexModel.change(
                mapKeys[0].change(
                    Change(AnyValueMapIndexModel.ref { mapValues at "k1x" } with "m4")
                )
            )
        )

        updateListenerTester(
            dataStore,
            AnyValueMapIndexModel.scan(
                order = AnyValueMapIndexModel.ref { mapValues.anyKey() }.ascending(),
                limit = 3u
            ),
            2
        ) { responses ->
            assertIs<InitialValuesUpdate<*>>(responses[0].await())

            val selectedCandidateDelete = Change(
                AnyValueMapIndexModel.ref { mapValues at "k1" } with null
            )
            dataStore.execute(
                AnyValueMapIndexModel.change(
                    mapKeys[0].change(selectedCandidateDelete)
                )
            )

            assertIs<ChangeUpdate<AnyValueMapIndexModel>>(responses[1].await()).apply {
                expect(mapKeys[0]) { key }
                expect(true) { selectedCandidateDelete in changes }
            }
        }
    }

    private suspend fun executeChangeUpdatesMapRefToAnyIndexRequest() {
        val changeResponse = dataStore.execute(
            AnyValueMapIndexModel.change(
                mapKeys[0].change(
                    Change(
                        AnyValueMapIndexModel.ref { mapValues at "k0" } with "m3"
                    )
                )
            )
        )
        changeResponse.statuses.forEach {
            assertStatusIs<ChangeSuccess<AnyValueMapIndexModel>>(it)
        }

        val scanResponse = dataStore.execute(
            AnyValueMapIndexModel.scan(
                where = Equals(
                    AnyValueMapIndexModel.ref { mapValues.anyKey() } with "k0"
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("a")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeChangeUpdatesIncMapRefToAnyIndexRequest() {
        val changeResponse = dataStore.execute(
            AnyValueIncMapIndexModel.change(
                incMapKeys[0].change(
                    Change(
                        AnyValueIncMapIndexModel.ref { incMapValues at 4u } with "i2"
                    )
                )
            )
        )
        changeResponse.statuses.forEach {
            assertStatusIs<ChangeSuccess<AnyValueIncMapIndexModel>>(it)
        }

        val scanResponse = dataStore.execute(
            AnyValueIncMapIndexModel.scan(
                where = Equals(
                    AnyValueIncMapIndexModel.ref { incMapValues.anyKey() } with 4u
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("a")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

    private suspend fun executeChangeUpdatesSetRefToAnyIndexRequest() {
        val changeResponse = dataStore.execute(
            AnyValueSetIndexModel.change(
                setKeys[0].change(
                    SetChange(
                        AnyValueSetIndexModel.ref { setValues }.change(
                            addValues = setOf("s0")
                        )
                    )
                )
            )
        )
        changeResponse.statuses.forEach {
            assertStatusIs<ChangeSuccess<AnyValueSetIndexModel>>(it)
        }

        val scanResponse = dataStore.execute(
            AnyValueSetIndexModel.scan(
                where = Equals(
                    AnyValueSetIndexModel.ref { setValues.any() } with "s0"
                )
            )
        )

        assertIs<FetchByIndexScan>(scanResponse.dataFetchType)
        expect(listOf("a")) {
            scanResponse.values.map { it.values { name } }.distinct()
        }
    }

}
