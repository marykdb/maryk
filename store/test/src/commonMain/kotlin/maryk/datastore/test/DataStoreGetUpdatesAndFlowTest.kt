package maryk.datastore.test

import maryk.core.properties.types.Key
import maryk.core.query.changes.Change
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.filters.Not
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.getChanges
import maryk.core.query.requests.getUpdates
import maryk.core.query.responses.FetchByKey
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.ChangeUpdate
import maryk.core.query.responses.updates.InitialChangesUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.OrderedKeysUpdate
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalReason.SoftDelete
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.IsDataStore
import maryk.test.models.SimpleMarykModel
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.expect

class DataStoreGetUpdatesAndFlowTest(
    val dataStore: IsDataStore
) : IsDataStoreTest {
    private val testKeys = mutableListOf<Key<SimpleMarykModel>>()
    private var lowestVersion = ULong.MAX_VALUE
    private var highestInitVersion = ULong.MIN_VALUE

    override val allTests = mapOf(
        "executeSimpleGetUpdatesRequest" to ::executeSimpleGetUpdatesRequest,
        "executeGetUpdatesToVersionIncludesChangeAtBound" to ::executeGetUpdatesToVersionIncludesChangeAtBound,
        "executeGetValuesAsFlowRequest" to ::executeGetValuesAsFlowRequest,
        "executeGetChangesAsFlowRequest" to ::executeGetChangesAsFlowRequest,
        "executeGetUpdatesAsFlowRequest" to ::executeGetUpdatesAsFlowRequest,
        "executeGetUpdatesAsFlowWithMutableWhereRequest" to ::executeGetUpdatesAsFlowWithMutableWhereRequest,
        "executeGetFlowTracksInitiallyMissingAndReaddedRequestedKey" to ::executeGetFlowTracksInitiallyMissingAndReaddedRequestedKey,
        "executeGetFlowTracksRequestedKeyEnteringMutableFilter" to ::executeGetFlowTracksRequestedKeyEnteringMutableFilter,
        "executeGetChangesFlowTracksKeyWithEmptyInitialHistory" to ::executeGetChangesFlowTracksKeyWithEmptyInitialHistory,
        "executeGetFlowTracksSoftDeleteAndUndelete" to ::executeGetFlowTracksSoftDeleteAndUndelete,
        "executeGetFlowIncludingSoftDeletedTracksDeleteState" to ::executeGetFlowIncludingSoftDeletedTracksDeleteState,
        "executeGetFlowUsesFinalSoftDeleteState" to ::executeGetFlowUsesFinalSoftDeleteState,
        "executeGetUpdatesWithInitChangesAsFlowRequest" to ::executeGetUpdatesWithInitChangesAsFlowRequest
    )

    override suspend fun initData() {
        val addResponse = dataStore.execute(
            SimpleMarykModel.add(
                SimpleMarykModel.create { value with "haha1" },
                SimpleMarykModel.create { value with "haha2" },
                SimpleMarykModel.create { value with "haha3" },
            )
        )
        addResponse.statuses.forEach { status ->
            val response = assertStatusIs<AddSuccess<SimpleMarykModel>>(status)
            testKeys.add(response.key)
            if (response.version < lowestVersion) {
                // Add lowest version for scan test
                lowestVersion = response.version
            }
            if (response.version > highestInitVersion) {
                highestInitVersion = response.version
            }
        }
    }

    override suspend fun resetData() {
        dataStore.execute(
            SimpleMarykModel.delete(*testKeys.toTypedArray(), hardDelete = true)
        ).statuses.forEach {
            assertStatusIs<DeleteSuccess<*>>(it)
        }
        testKeys.clear()
        lowestVersion = ULong.MAX_VALUE
        highestInitVersion = ULong.MIN_VALUE
    }

    private suspend fun executeSimpleGetUpdatesRequest() {
        val getResponse = dataStore.execute(
            SimpleMarykModel.getUpdates(testKeys[0], testKeys[1])
        )

        expect(3) { getResponse.updates.size }
        expect(FetchByKey) {getResponse.dataFetchType}

        assertIs<OrderedKeysUpdate<*>>(getResponse.updates[0]).apply {
            assertEquals(listOf(testKeys[0], testKeys[1]), keys)
            assertNull(sortingKeys)
            assertEquals(highestInitVersion, version)
        }

        assertIs<AdditionUpdate<SimpleMarykModel>>(getResponse.updates[1]).apply {
            assertEquals(testKeys[0], key)
            assertEquals(SimpleMarykModel.create { value with "haha1" }, values)
        }

        assertIs<AdditionUpdate<SimpleMarykModel>>(getResponse.updates[2]).apply {
            assertEquals(testKeys[1], key)
            assertEquals(SimpleMarykModel.create { value with "haha2" }, values)
        }
    }

    private suspend fun executeGetUpdatesToVersionIncludesChangeAtBound() {
        if (!dataStore.keepAllVersions) return

        val change = Change(SimpleMarykModel.ref { value } with "habound")
        val changeVersion = assertStatusIs<ChangeSuccess<SimpleMarykModel>>(
            dataStore.execute(SimpleMarykModel.change(testKeys[0].change(change))).statuses.single()
        ).version

        val response = dataStore.execute(
            SimpleMarykModel.getUpdates(
                testKeys[0],
                fromVersion = changeVersion,
                toVersion = changeVersion,
            )
        )

        assertIs<ChangeUpdate<SimpleMarykModel>>(response.updates.last()).apply {
            assertEquals(changeVersion, version)
            assertEquals(listOf(change), changes)
        }
    }

    private suspend fun executeGetValuesAsFlowRequest() = updateListenerTester(
        dataStore,
        SimpleMarykModel.get(testKeys[0], testKeys[1]),
        2
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
            assertEquals(listOf(testKeys[0], testKeys[1]), values.map { it.key })
            assertEquals(highestInitVersion, version)
        }

        val change1 = Change(SimpleMarykModel.ref { value } with "haha 55")
        dataStore.execute(SimpleMarykModel.change(
            testKeys[0].change(change1)
        ))

        val changeUpdate1 = responses[1].await()
        assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(change1), changes)
        }
    }

    private suspend fun executeGetChangesAsFlowRequest() = updateListenerTester(
        dataStore,
        SimpleMarykModel.getChanges(testKeys[0], testKeys[1]),
        2
    ) { responses ->
        assertIs<InitialChangesUpdate<*>>(responses[0].await()).apply {
            assertEquals(listOf(testKeys[0], testKeys[1]), changes.map { it.key })
            assertEquals(highestInitVersion, version)
        }

        val change1 = Change(SimpleMarykModel.ref { value } with "haha 66")
        dataStore.execute(SimpleMarykModel.change(
            testKeys[0].change(change1)
        ))

        val changeUpdate1 = responses[1].await()
        assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(change1), changes)
        }
    }

    private suspend fun executeGetUpdatesAsFlowRequest() = updateListenerTester(
        dataStore,
        SimpleMarykModel.getUpdates(testKeys[0], testKeys[1], fromVersion = highestInitVersion + 1uL),
        7
    ) { responses ->
        assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
            assertEquals(listOf(testKeys[0], testKeys[1]), keys)
            assertEquals(highestInitVersion, version)
        }
        assertEquals(emptyList(), assertIs<InitialValuesUpdate<SimpleMarykModel>>(responses[1].await()).values)
        for (index in 0..1) {
            val row = assertIs<AdditionUpdate<SimpleMarykModel>>(responses[index + 2].await())
            assertEquals(testKeys[index], row.key)
            assertEquals(index, row.insertionIndex)
        }

        val change1 = Change(SimpleMarykModel.ref { value } with "haha5")
        dataStore.execute(SimpleMarykModel.change(
            testKeys[0].change(change1)
        ))

        val changeUpdate1 = responses[4].await()
        assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(change1), changes)
        }

        val change2 = Change(SimpleMarykModel.ref { value } with "haha6")
        dataStore.execute(SimpleMarykModel.change(
            testKeys[1].change(change2)
        ))

        // This change should be ignored, otherwise key is wrong after changeUpdate2 check
        dataStore.execute(SimpleMarykModel.change(
            testKeys[2].change(change2)
        ))

        val changeUpdate2 = responses[5].await()
        assertIs<ChangeUpdate<*>>(changeUpdate2).apply {
            assertEquals(testKeys[1], key)
            assertEquals(listOf(change2), changes)
        }

        dataStore.execute(SimpleMarykModel.delete(testKeys[1]))

        val removalUpdate1 = responses[6].await()
        assertIs<RemovalUpdate<*>>(removalUpdate1).apply {
            assertEquals(testKeys[1], key)
            assertEquals(SoftDelete, reason)
        }
    }

    private suspend fun executeGetUpdatesAsFlowWithMutableWhereRequest() = updateListenerTester(
        dataStore,
        SimpleMarykModel.getUpdates(
            testKeys[0],
            testKeys[1],
            where = Not(Equals(SimpleMarykModel.ref { value } with "haha0")),
            fromVersion = highestInitVersion + 1uL
        ),
        6
    ) { responses ->
        assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
            assertEquals(listOf(testKeys[0], testKeys[1]), keys)
            assertEquals(highestInitVersion, version)
        }
        assertEquals(emptyList(), assertIs<InitialValuesUpdate<SimpleMarykModel>>(responses[1].await()).values)
        for (index in 0..1) {
            val row = assertIs<AdditionUpdate<SimpleMarykModel>>(responses[index + 2].await())
            assertEquals(testKeys[index], row.key)
            assertEquals(index, row.insertionIndex)
        }

        val change1 = Change(SimpleMarykModel.ref { value } with "haha5")
        dataStore.execute(SimpleMarykModel.change(
            testKeys[0].change(change1)
        ))

        val changeUpdate1 = responses[4].await()
        assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(change1), changes)
        }

        val change2 = Change(SimpleMarykModel.ref { value } with "haha0")
        dataStore.execute(SimpleMarykModel.change(
            testKeys[1].change(change2)
        ))

        val changeUpdate2 = responses[5].await()
        assertIs<RemovalUpdate<*>>(changeUpdate2).apply {
            assertEquals(testKeys[1], key)
            assertEquals(NotInRange, reason)
        }
    }

    private suspend fun executeGetFlowTracksInitiallyMissingAndReaddedRequestedKey() {
        val key = testKeys[2]
        assertStatusIs<DeleteSuccess<SimpleMarykModel>>(
            dataStore.execute(SimpleMarykModel.delete(key, hardDelete = true)).statuses.single()
        )

        updateListenerTester(
            dataStore,
            SimpleMarykModel.get(key),
            4
        ) { responses ->
            assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
                assertEquals(emptyList(), values)
            }

            assertStatusIs<AddSuccess<SimpleMarykModel>>(
                dataStore.execute(
                    SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha first presence" })
                ).statuses.single()
            )
            assertIs<AdditionUpdate<*>>(responses[1].await()).apply {
                assertEquals(key, this.key)
                assertEquals(0, insertionIndex)
            }

            assertStatusIs<DeleteSuccess<SimpleMarykModel>>(
                dataStore.execute(SimpleMarykModel.delete(key, hardDelete = true)).statuses.single()
            )
            assertIs<RemovalUpdate<*>>(responses[2].await()).apply {
                assertEquals(key, this.key)
            }

            assertStatusIs<AddSuccess<SimpleMarykModel>>(
                dataStore.execute(
                    SimpleMarykModel.add(key to SimpleMarykModel.create { value with "ha second presence" })
                ).statuses.single()
            )
            assertIs<AdditionUpdate<*>>(responses[3].await()).apply {
                assertEquals(key, this.key)
                assertEquals(0, insertionIndex)
            }
        }
    }

    private suspend fun executeGetFlowTracksRequestedKeyEnteringMutableFilter() = updateListenerTester(
        dataStore,
        SimpleMarykModel.get(
            testKeys[0],
            where = Equals(SimpleMarykModel.ref { value } with "ha inside")
        ),
        4
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await()).apply {
            assertEquals(emptyList(), values)
        }

        dataStore.execute(
            SimpleMarykModel.change(
                testKeys[0].change(Change(SimpleMarykModel.ref { value } with "ha inside"))
            )
        )
        assertIs<AdditionUpdate<*>>(responses[1].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(0, insertionIndex)
        }

        dataStore.execute(
            SimpleMarykModel.change(
                testKeys[0].change(Change(SimpleMarykModel.ref { value } with "ha outside"))
            )
        )
        assertIs<RemovalUpdate<*>>(responses[2].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(NotInRange, reason)
        }

        dataStore.execute(
            SimpleMarykModel.change(
                testKeys[0].change(Change(SimpleMarykModel.ref { value } with "ha inside"))
            )
        )
        assertIs<AdditionUpdate<*>>(responses[3].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(0, insertionIndex)
        }
    }

    private suspend fun executeGetChangesFlowTracksKeyWithEmptyInitialHistory() = updateListenerTester(
        dataStore,
        SimpleMarykModel.getChanges(
            testKeys[0],
            fromVersion = highestInitVersion + 1uL
        ),
        2
    ) { responses ->
        assertIs<InitialChangesUpdate<*>>(responses[0].await()).apply {
            assertEquals(emptyList(), changes)
        }

        val change = Change(SimpleMarykModel.ref { value } with "ha after empty history")
        dataStore.execute(SimpleMarykModel.change(testKeys[0].change(change)))

        assertIs<ChangeUpdate<*>>(responses[1].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(change), changes)
        }
    }

    private suspend fun executeGetFlowTracksSoftDeleteAndUndelete() = updateListenerTester(
        dataStore,
        SimpleMarykModel.get(testKeys[0]),
        3
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await())

        dataStore.execute(SimpleMarykModel.delete(testKeys[0]))
        assertIs<RemovalUpdate<*>>(responses[1].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(SoftDelete, reason)
        }

        dataStore.execute(
            SimpleMarykModel.change(testKeys[0].change(ObjectSoftDeleteChange(false)))
        )
        assertIs<AdditionUpdate<*>>(responses[2].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(false, isDeleted)
        }
    }

    private suspend fun executeGetFlowIncludingSoftDeletedTracksDeleteState() = updateListenerTester(
        dataStore,
        SimpleMarykModel.get(testKeys[0], filterSoftDeleted = false),
        3
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await())

        dataStore.execute(SimpleMarykModel.delete(testKeys[0]))
        assertIs<ChangeUpdate<*>>(responses[1].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(ObjectSoftDeleteChange(true)), changes)
        }

        dataStore.execute(
            SimpleMarykModel.change(testKeys[0].change(ObjectSoftDeleteChange(false)))
        )
        assertIs<ChangeUpdate<*>>(responses[2].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(ObjectSoftDeleteChange(false)), changes)
        }
    }

    private suspend fun executeGetFlowUsesFinalSoftDeleteState() = updateListenerTester(
        dataStore,
        SimpleMarykModel.get(testKeys[0]),
        2
    ) { responses ->
        assertIs<InitialValuesUpdate<*>>(responses[0].await())

        val deleteTransitions = listOf(
            ObjectSoftDeleteChange(true),
            ObjectSoftDeleteChange(false)
        )
        dataStore.execute(
            SimpleMarykModel.change(testKeys[0].change(*deleteTransitions.toTypedArray()))
        )

        assertIs<ChangeUpdate<*>>(responses[1].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(0, index)
            assertEquals(deleteTransitions, changes)
        }
    }

    private suspend fun executeGetUpdatesWithInitChangesAsFlowRequest() = updateListenerTester(
        dataStore,
        SimpleMarykModel.getUpdates(testKeys[0], testKeys[2]),
        5
    ) { responses ->
        assertIs<OrderedKeysUpdate<*>>(responses[0].await()).apply {
            assertEquals(listOf(testKeys[0], testKeys[2]), keys)
            assertEquals(highestInitVersion, version)
        }

        assertEquals(emptyList(), assertIs<InitialValuesUpdate<SimpleMarykModel>>(responses[1].await()).values)
        assertIs<AdditionUpdate<SimpleMarykModel>>(responses[2].await()).apply {
            assertEquals(testKeys[0], key)
            assertEquals(highestInitVersion, version)
            assertEquals(lowestVersion, recordVersion ?: version)
            assertEquals(
                SimpleMarykModel.create {
                    value with "haha1"
                },
                values
            )
        }
        assertIs<AdditionUpdate<SimpleMarykModel>>(responses[3].await()).apply {
            assertEquals(testKeys[2], key)
            assertEquals(highestInitVersion, version)
            assertEquals(
                SimpleMarykModel.create {
                    value with "haha3"
                },
                values
            )
        }

        val change1 = Change(SimpleMarykModel.ref { value } with "haha5")
        dataStore.execute(SimpleMarykModel.change(
            testKeys[0].change(change1)
        ))

        val changeUpdate1 = responses[4].await()
        assertIs<ChangeUpdate<*>>(changeUpdate1).apply {
            assertEquals(testKeys[0], key)
            assertEquals(listOf(change1), changes)
        }
    }
}
