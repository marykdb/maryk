package maryk.datastore.shared.updates

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import maryk.core.models.IsRootDataModel
import maryk.core.models.graph
import maryk.core.models.key
import maryk.core.processors.datastore.scanRange.createScanRange
import maryk.core.properties.graph.RootPropRefGraph
import maryk.core.properties.types.Bytes
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.IndexChange
import maryk.core.query.changes.IndexDelete
import maryk.core.query.changes.IndexUpdate
import maryk.core.query.orders.Direction
import maryk.core.query.orders.ascending
import maryk.core.query.orders.descending
import maryk.core.query.requests.IsFlowRequest
import maryk.core.query.requests.IsStoreRequest
import maryk.core.query.requests.GetRequest
import maryk.core.query.requests.ScanRequest
import maryk.core.query.requests.ScanUpdatesRequest
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByUpdateHistoryIndex
import maryk.core.query.responses.IsDataResponse
import maryk.core.query.responses.IsResponse
import maryk.core.query.responses.UpdateResponse
import maryk.core.query.responses.UpdatesResponse
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.ProcessResponse
import maryk.test.models.AnyValueMapIndexModel
import maryk.datastore.shared.IsDataStore
import maryk.lib.extensions.compare.compareTo
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class UpdateListenerForScanTest {
    @Test
    fun projectedIndexScansKeepOrderingStateWhenDeleteRefillsResult() = runTest {
        listOf(Direction.ASC, Direction.DESC).forEach { direction ->
            listOf(1u, 2u).forEach { limit ->
                projectedIndexScanDeleteRefill(direction, limit)
            }
        }
    }

    private suspend fun projectedIndexScanDeleteRefill(direction: Direction, limit: UInt) {
        val valuesByKey = listOf(
            AnyValueMapIndexModel.key(ByteArray(16) { 1 }) to AnyValueMapIndexModel.create {
                name with "first"
                mapValues with mapOf("a" to "a")
            },
            AnyValueMapIndexModel.key(ByteArray(16) { 2 }) to AnyValueMapIndexModel.create {
                name with "second"
                mapValues with mapOf("b" to "b")
            },
            AnyValueMapIndexModel.key(ByteArray(16) { 3 }) to AnyValueMapIndexModel.create {
                name with "third"
                mapValues with mapOf("c" to "c")
            }
        )
        val orderedValues = when (direction) {
            Direction.ASC -> valuesByKey
            Direction.DESC -> valuesByKey.reversed()
        }
        val initialValues = orderedValues.take(limit.toInt())
        val deleted = initialValues.first()
        val refill = orderedValues[limit.toInt()]
        val updatedRefillValues = refill.second.copy {
            mapValues with mapOf("z" to "z")
        }
        val select = AnyValueMapIndexModel.graph { listOf(name) }
        val orderReference = AnyValueMapIndexModel.ref { mapValues.anyKey() }
        val request = AnyValueMapIndexModel.scan(
            select = select,
            order = when (direction) {
                Direction.ASC -> orderReference.ascending()
                Direction.DESC -> orderReference.descending()
            },
            limit = limit
        )
        val listener = UpdateListenerForScan(
            request = request,
            scanRange = AnyValueMapIndexModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            response = ValuesResponse(
                dataModel = AnyValueMapIndexModel,
                values = initialValues.map { (key, values) ->
                    ValuesWithMetaData(key, values, firstVersion = 1uL, lastVersion = 1uL, isDeleted = false)
                }
            )
        )
        val openingKeys = listener.matchingKeys.value
        val openingOrder = checkNotNull(listener.sortedValues).value
        val expectedOrder = openingOrder.map { it.copyOf() }
        var refillSelect: RootPropRefGraph<AnyValueMapIndexModel>? = select
        val dataStore = object : IsDataStore {
            override val dataModelsById = emptyMap<UInt, IsRootDataModel>()
            override val dataModelIdsByString = emptyMap<String, UInt>()
            override val keepAllVersions = false
            override val keepUpdateHistoryIndex = false
            override val supportsFuzzyQualifierFiltering = false
            override val supportsSubReferenceFiltering = false

            @Suppress("UNCHECKED_CAST")
            override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                request: RQ
            ): RP {
                return when (request) {
                    is ScanRequest<*> -> {
                        refillSelect = (request as ScanRequest<AnyValueMapIndexModel>).select
                        ValuesResponse(
                            dataModel = AnyValueMapIndexModel,
                            values = listOf(
                                ValuesWithMetaData(
                                    key = refill.first,
                                    values = refill.second.filterWithSelect(refillSelect),
                                    firstVersion = 1uL,
                                    lastVersion = 2uL,
                                    isDeleted = false
                                )
                            )
                        ) as RP
                    }
                    is GetRequest<*> -> ValuesResponse(
                        dataModel = AnyValueMapIndexModel,
                        values = listOf(
                            ValuesWithMetaData(
                                key = refill.first,
                                values = updatedRefillValues,
                                firstVersion = 1uL,
                                lastVersion = 3uL,
                                isDeleted = false
                            )
                        )
                    ) as RP
                    else -> error("unexpected request $request")
                }
            }

            override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                request: RQ
            ): Flow<IsUpdateResponse<DM>> = error("unused")

            override suspend fun <DM : IsRootDataModel> processUpdate(
                updateResponse: UpdateResponse<DM>
            ): ProcessResponse<DM> = error("unused")

            override suspend fun close() = Unit

            override suspend fun closeAllListeners() = Unit
        }

        listener.process(
            Update.Deletion(AnyValueMapIndexModel, deleted.first, version = 2uL, isHardDelete = true),
            dataStore
        )
        val index = AnyValueMapIndexModel.Meta.indexes!!.first()
        val oldIndexKey = index.toStorageByteArraysForIndex(refill.second, refill.first.bytes).single()
        val updatedIndexKey = index.toStorageByteArraysForIndex(updatedRefillValues, refill.first.bytes).single()
        listener.process(
            Update.Change(
                dataModel = AnyValueMapIndexModel,
                key = refill.first,
                version = 3uL,
                changes = listOf(
                    IndexChange(
                        listOf(IndexUpdate(index.referenceStorageByteArray, Bytes(updatedIndexKey), Bytes(oldIndexKey)))
                    )
                )
            ),
            dataStore
        )
        val additions = withTimeout(200.milliseconds) {
            listener.getFlow().take(3).toList().filterIsInstance<AdditionUpdate<*>>()
        }

        assertEquals(null, refillSelect)
        assertEquals(initialValues.map { it.first }, openingKeys)
        assertEquals(expectedOrder.size, openingOrder.size)
        expectedOrder.forEachIndexed { i, bytes -> assertContentEquals(bytes, openingOrder[i]) }
        assertEquals(
            when (direction) {
                Direction.ASC -> initialValues.drop(1).map { it.first } + refill.first
                Direction.DESC -> listOf(refill.first) + initialValues.drop(1).map { it.first }
            },
            listener.matchingKeys.value
        )
        assertEquals(refill.first, additions.single().key)
        assertEquals(refill.second.filterWithSelect(select), additions.single().values)
    }

    @Test
    fun closeCompletesFlowAfterInitialResponse() = runTest {
        val key = AnyValueMapIndexModel.key(ByteArray(16) { 1 })
        val values = AnyValueMapIndexModel.create {
            name with "a"
            mapValues with mapOf("k" to "v")
        }
        val request = AnyValueMapIndexModel.scanUpdates(limit = 1u)
        val listener = UpdateListenerForScan(
            request = request,
            scanRange = AnyValueMapIndexModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            response = ValuesResponse(
                dataModel = AnyValueMapIndexModel,
                values = listOf(
                    ValuesWithMetaData(
                        key = key,
                        values = values,
                        firstVersion = 1uL,
                        lastVersion = 1uL,
                        isDeleted = false
                    )
                )
            )
        )

        val updates = mutableListOf<IsUpdateResponse<AnyValueMapIndexModel>>()
        val job = launch { listener.getFlow().toList(updates) }

        yield()
        listener.close()
        job.join()

        assertEquals(1, updates.size)
        assertIs<InitialValuesUpdate<*>>(updates.single())
    }

    @Test
    fun movingAnIndexedRowKeepsPriorSnapshotsAndUpdatesItsSortKey() = runTest {
        val model = AnyValueMapIndexModel
        val keys = List(3) { n -> model.key(ByteArray(16) { n.toByte() }) }
        fun values(word: String) = model.create {
            name with word
            mapValues with mapOf(word to word)
        }
        val request = model.scanUpdates(order = model.ref { mapValues.anyKey() }.ascending(), limit = 4u)
        val listener = UpdateListenerForScan(
            request, model.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            ValuesResponse(dataModel = model, values = listOf("b", "d", "f").mapIndexed { i, word ->
                ValuesWithMetaData(keys[i], values(word), 1uL, 1uL, false)
            }),
        )
        val order = checkNotNull(listener.sortedValues)
        val key = keys[1]
        for ((i, move) in listOf("a" to 0, "z" to 2, "g" to 2, "e" to 1).withIndex()) {
            val before = listener.matchingKeys.value
            val expected = before.toList()
            val oldOrder = order.value
            val oldBytes = oldOrder.map { it.copyOf() }
            val row = values(move.first)
            var destination: Int? = null
            listener.changeOrder(Update.Change(model, key, i.toULong() + 2uL, emptyList()), row) { position, _ ->
                destination = position
            }
            assertEquals(move.second, destination)
            assertEquals(expected, before)
            oldBytes.forEachIndexed { n, bytes -> assertContentEquals(bytes, oldOrder[n]) }
            assertEquals(keys.toMutableList().apply { removeAt(1); add(move.second, key) }, listener.matchingKeys.value)
            assertContentEquals(listener.resolveIndexKey(row, key.bytes), order.value[move.second])
        }
    }

    @Test
    fun changeOrderHandlesMultipleUpdatesForSameIndex() = runTest {
        val key = AnyValueMapIndexModel.key(ByteArray(16) { 1 })

        val oldValues = AnyValueMapIndexModel.create {
            name with "a"
            mapValues with mapOf("k2" to "v2")
        }
        val newValues = AnyValueMapIndexModel.create {
            name with "a"
            mapValues with mapOf("k0" to "v0", "k8" to "v8")
        }

        val index = AnyValueMapIndexModel.Meta.indexes!!.first()
        val oldIndexKeys = index.toStorageByteArraysForIndex(oldValues, key.bytes)
        val newIndexKeys = index.toStorageByteArraysForIndex(newValues, key.bytes)
        val oldKeyK2 = oldIndexKeys.single()
        val newKeyK0 = newIndexKeys.minWithOrNull { a, b -> a compareTo b }!!
        val newKeyK8 = newIndexKeys.maxWithOrNull { a, b -> a compareTo b }!!

        val request = AnyValueMapIndexModel.scanUpdates(
            order = AnyValueMapIndexModel.ref { mapValues.anyKey() }.ascending(),
            limit = 1u
        )
        val response = ValuesResponse(
            dataModel = AnyValueMapIndexModel,
            values = listOf(
                ValuesWithMetaData(
                    key = key,
                    values = oldValues,
                    firstVersion = 1uL,
                    lastVersion = 1uL,
                    isDeleted = false
                )
            )
        )
        val listener = UpdateListenerForScan(
            request = request,
            scanRange = AnyValueMapIndexModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            response = response
        )

        var handledIndex: Int? = null
        var orderChanged = false

        listener.changeOrder(
            Update.Change(
                dataModel = AnyValueMapIndexModel,
                key = key,
                version = 2uL,
                changes = listOf(
                    IndexChange(
                        listOf(
                            IndexDelete(index.referenceStorageByteArray, Bytes(oldKeyK2)),
                            IndexUpdate(index.referenceStorageByteArray, Bytes(newKeyK8), null),
                            IndexUpdate(index.referenceStorageByteArray, Bytes(newKeyK0), null)
                        )
                    )
                )
            )
        ) { newIndex, changed ->
            handledIndex = newIndex
            orderChanged = changed
        }

        assertEquals(0, handledIndex)
        assertTrue(orderChanged)
        assertEquals(listOf(key), listener.matchingKeys.value)
        assertContentEquals(newKeyK0, listener.sortedValues?.value?.single())
    }

    @Test
    fun updateHistoryRollbackRestoresOriginalKeysWhenFetchReturnsNoMatch() = runTest {
        val existingKey = AnyValueMapIndexModel.key(ByteArray(16) { 1 })
        val changedKey = AnyValueMapIndexModel.key(ByteArray(16) { 2 })

        val request = AnyValueMapIndexModel.scanUpdates(limit = 1u)
        val listener = UpdateListenerForScan(
            request = request,
            scanRange = AnyValueMapIndexModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            response = UpdatesResponse(
                dataModel = AnyValueMapIndexModel,
                updates = listOf(OrderedKeysUpdate(listOf(existingKey), version = 1uL)),
                dataFetchType = FetchByUpdateHistoryIndex()
            )
        )

        listener.process(
            Update.Change(
                dataModel = AnyValueMapIndexModel,
                key = changedKey,
                version = 2uL,
                changes = emptyList()
            ),
            object : IsDataStore {
                override val dataModelsById = emptyMap<UInt, IsRootDataModel>()
                override val dataModelIdsByString = emptyMap<String, UInt>()
                override val keepAllVersions = false
                override val keepUpdateHistoryIndex = true
                override val supportsFuzzyQualifierFiltering = false
                override val supportsSubReferenceFiltering = false

                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                    request: RQ
                ): RP = ValuesResponse(
                    dataModel = AnyValueMapIndexModel,
                    values = emptyList()
                ) as RP

                override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                    request: RQ
                ): Flow<IsUpdateResponse<DM>> = error("unused")

                override suspend fun <DM : IsRootDataModel> processUpdate(
                    updateResponse: UpdateResponse<DM>
                ): ProcessResponse<DM> = error("unused")

                override suspend fun close() = Unit

                override suspend fun closeAllListeners() = Unit
            }
        )

        assertEquals(listOf(existingKey), listener.matchingKeys.value)
    }

    @Test
    fun indexScanRollbackRestoresOriginalSortedKeysWhenFetchReturnsNoMatch() = runTest {
        val existingKey = AnyValueMapIndexModel.key(ByteArray(16) { 1 })
        val changedKey = AnyValueMapIndexModel.key(ByteArray(16) { 2 })
        val existingValues = AnyValueMapIndexModel.create {
            name with "existing"
            mapValues with mapOf("k5" to "v5")
        }
        val candidateValues = AnyValueMapIndexModel.create {
            name with "candidate"
            mapValues with mapOf("k0" to "v0")
        }
        val index = AnyValueMapIndexModel.Meta.indexes!!.first()
        val existingIndexKey = index.toStorageByteArraysForIndex(existingValues, existingKey.bytes).single()
        val candidateIndexKey = index.toStorageByteArraysForIndex(candidateValues, changedKey.bytes).single()

        val request = AnyValueMapIndexModel.scanUpdates(
            order = AnyValueMapIndexModel.ref { mapValues.anyKey() }.ascending(),
            limit = 1u
        )
        val listener = UpdateListenerForScan(
            request = request,
            scanRange = AnyValueMapIndexModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            response = ValuesResponse(
                dataModel = AnyValueMapIndexModel,
                values = listOf(
                    ValuesWithMetaData(
                        key = existingKey,
                        values = existingValues,
                        firstVersion = 1uL,
                        lastVersion = 1uL,
                        isDeleted = false
                    )
                )
            )
        )

        listener.process(
            Update.Change(
                dataModel = AnyValueMapIndexModel,
                key = changedKey,
                version = 2uL,
                changes = listOf(
                    IndexChange(
                        listOf(IndexUpdate(index.referenceStorageByteArray, Bytes(candidateIndexKey), null))
                    )
                )
            ),
            object : IsDataStore {
                override val dataModelsById = emptyMap<UInt, IsRootDataModel>()
                override val dataModelIdsByString = emptyMap<String, UInt>()
                override val keepAllVersions = false
                override val keepUpdateHistoryIndex = false
                override val supportsFuzzyQualifierFiltering = false
                override val supportsSubReferenceFiltering = false

                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                    request: RQ
                ): RP = ValuesResponse(
                    dataModel = AnyValueMapIndexModel,
                    values = emptyList()
                ) as RP

                override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                    request: RQ
                ): Flow<IsUpdateResponse<DM>> = error("unused")

                override suspend fun <DM : IsRootDataModel> processUpdate(
                    updateResponse: UpdateResponse<DM>
                ): ProcessResponse<DM> = error("unused")

                override suspend fun close() = Unit

                override suspend fun closeAllListeners() = Unit
            }
        )

        assertEquals(listOf(existingKey), listener.matchingKeys.value)
        assertContentEquals(existingIndexKey, listener.sortedValues?.value?.single())
    }

    @Test
    fun updateHistoryRefillPreservesFromVersionAndMaxVersions() = runTest {
        val existingKey = AnyValueMapIndexModel.key(ByteArray(16) { 1 })

        val request = AnyValueMapIndexModel.scanUpdates(
            fromVersion = 44uL,
            maxVersions = 5u,
            limit = 1u
        )
        val listener = UpdateListenerForScan(
            request = request,
            scanRange = AnyValueMapIndexModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            response = UpdatesResponse(
                dataModel = AnyValueMapIndexModel,
                updates = listOf(OrderedKeysUpdate(listOf(existingKey), version = 50uL)),
                dataFetchType = FetchByUpdateHistoryIndex()
            )
        )

        var refillRequest: ScanUpdatesRequest<AnyValueMapIndexModel>? = null

        listener.process(
            Update.Deletion(
                dataModel = AnyValueMapIndexModel,
                key = existingKey,
                version = 51uL,
                isHardDelete = true
            ),
            object : IsDataStore {
                override val dataModelsById = emptyMap<UInt, IsRootDataModel>()
                override val dataModelIdsByString = emptyMap<String, UInt>()
                override val keepAllVersions = true
                override val keepUpdateHistoryIndex = true
                override val supportsFuzzyQualifierFiltering = false
                override val supportsSubReferenceFiltering = false

                @Suppress("UNCHECKED_CAST")
                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                    request: RQ
                ): RP {
                    refillRequest = assertIs<ScanUpdatesRequest<AnyValueMapIndexModel>>(request)
                    return UpdatesResponse(
                        dataModel = AnyValueMapIndexModel,
                        updates = listOf(OrderedKeysUpdate(emptyList(), version = 51uL)),
                        dataFetchType = FetchByUpdateHistoryIndex(),
                        orderedView = InitialValuesUpdate(51uL, emptyList()),
                    ) as RP
                }

                override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                    request: RQ
                ): Flow<IsUpdateResponse<DM>> = error("unused")

                override suspend fun <DM : IsRootDataModel> processUpdate(
                    updateResponse: UpdateResponse<DM>
                ): ProcessResponse<DM> = error("unused")

                override suspend fun close() = Unit

                override suspend fun closeAllListeners() = Unit
            }
        )

        assertEquals(44uL, refillRequest?.fromVersion)
        assertEquals(5u, refillRequest?.maxVersions)
    }

    @Test
    fun updateHistoryAdditionEvictsOldTailAtLimit() = runTest {
        val oldKey = AnyValueMapIndexModel.key(ByteArray(16) { 1 })
        val newKey = AnyValueMapIndexModel.key(ByteArray(16) { 2 })
        val newValues = AnyValueMapIndexModel.create {
            name with "new"
            mapValues with mapOf("k" to "v")
        }
        val request = AnyValueMapIndexModel.scanUpdates(limit = 1u)
        val listener = UpdateListenerForScan(
            request = request,
            scanRange = AnyValueMapIndexModel.createScanRange(request.where, request.startKey?.bytes, request.includeStart),
            response = UpdatesResponse(
                dataModel = AnyValueMapIndexModel,
                updates = listOf(OrderedKeysUpdate(listOf(oldKey), version = 1uL)),
                dataFetchType = FetchByUpdateHistoryIndex()
            )
        )

        listener.process(
            Update.Addition(
                dataModel = AnyValueMapIndexModel,
                key = newKey,
                version = 2uL,
                values = newValues
            ),
            object : IsDataStore {
                override val dataModelsById = emptyMap<UInt, IsRootDataModel>()
                override val dataModelIdsByString = emptyMap<String, UInt>()
                override val keepAllVersions = false
                override val keepUpdateHistoryIndex = true
                override val supportsFuzzyQualifierFiltering = false
                override val supportsSubReferenceFiltering = false

                override suspend fun <DM : IsRootDataModel, RQ : IsStoreRequest<DM, RP>, RP : IsResponse> execute(
                    request: RQ
                ): RP = error("addition should not fetch")

                override suspend fun <DM : IsRootDataModel, RQ : IsFlowRequest<DM, RP>, RP : IsDataResponse<DM>> executeFlow(
                    request: RQ
                ): Flow<IsUpdateResponse<DM>> = error("unused")

                override suspend fun <DM : IsRootDataModel> processUpdate(
                    updateResponse: UpdateResponse<DM>
                ): ProcessResponse<DM> = error("unused")

                override suspend fun close() = Unit

                override suspend fun closeAllListeners() = Unit
            }
        )

        assertEquals(listOf(newKey), listener.matchingKeys.value)
    }
}
