package maryk.datastore.shared.updates

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import maryk.core.models.key
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.requests.get
import maryk.core.query.responses.ValuesResponse
import maryk.core.query.responses.updates.AdditionUpdate
import maryk.core.query.responses.updates.InitialValuesUpdate
import maryk.core.query.responses.updates.IsUpdateResponse
import maryk.core.query.responses.updates.RemovalReason.HardDelete
import maryk.core.query.responses.updates.RemovalReason.NotInRange
import maryk.core.query.responses.updates.RemovalUpdate
import maryk.datastore.shared.IsDataStore
import maryk.test.models.Log
import maryk.test.models.SimpleMarykModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class ReferencedRefreshBoundaryTest {
    @Test
    fun laterDeletionCannotRelabelEarlierSnapshot() = runTest { exercise(Scenario.LaterDeletes) }

    @Test
    fun coveredTargetCommitContributesToRefreshCheckpoint() = runTest { exercise(Scenario.CoveredTarget) }

    @Test
    fun oneRefreshReportsMembershipExitAndRefillTogether() = runTest { exercise(Scenario.Refill) }

    private enum class Scenario { LaterDeletes, CoveredTarget, Refill }

    private suspend fun exercise(scenario: Scenario) = coroutineScope {
        val model = SimpleMarykModel
        val target = Log
        val keyA = model.key(ByteArray(model.Meta.keyByteSize))
        val keyB = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        val keyTarget = target.key(ByteArray(target.Meta.keyByteSize))
        val valueA = model.create { value with "owner A" }
        val valueB = model.create { value with "owner B" }
        val rowA = ValuesWithMetaData(keyA, valueA, 1uL, 1uL, false)
        val rowB = ValuesWithMetaData(keyB, valueB, 2uL, 2uL, false)
        val listener = UpdateListenerForGet(model.get(keyA, keyB), ValuesResponse(model, listOf(rowA)))
        val targetModels = setOf(2u)
        val pending = PendingUpdateListener(targetModels)
        val actions = Channel<IsUpdateAction>(Channel.UNLIMITED)
        val events = Channel<IsUpdateResponse<SimpleMarykModel>>(Channel.UNLIMITED)
        val reachedRead = CompletableDeferred<Unit>()
        val continueRead = CompletableDeferred<Unit>()
        val activated = CompletableDeferred<Unit>()
        val dataStore = object : IsDataStore by ProcessUpdateActorTest.TestDataStore {
            override val dataModelsById = mapOf(1u to model, 2u to target)
            override val dataModelIdsByString = dataModelsById.entries.associate { (id, model) -> model.Meta.name to id }
        }
        val started = CompletableDeferred<Unit>()
        val actor = launch { dataStore.startProcessUpdateFlow(actions.receiveAsFlow(), started) }
        val collect = launch { listener.getFlow().collect(events::send) }
        var reads = 0
        val view = ReferencedView(listener, {
            if (++reads == 1) {
                val boundary = FlowSnapshotBoundary(if (scenario == Scenario.CoveredTarget) 2 else 1)
                val snapshot = if (scenario == Scenario.CoveredTarget) emptyList() else listOf(rowB)
                reachedRead.complete(Unit)
                continueRead.await()
                ReferencedViewSnapshot(snapshot, boundary)
            } else ReferencedViewSnapshot(emptyList(), FlowSnapshotBoundary(3))
        }, { _, _ -> if (scenario == Scenario.LaterDeletes) emptyList() else listOf(rowA) })
        try {
            started.await()
            actions.send(AddPendingUpdateListenerAction(1u, pending))
            actions.send(ActivatePendingUpdateListenerAction(1u, pending, listener, FlowSnapshotBoundary(0), activated,
                refreshReferencedView = { notices, queued ->
                    view.refresh(notices) {
                        val routed = CompletableDeferred<Unit>()
                        actions.send(ReferencedViewFence(routed))
                        routed.await()
                        queued()
                    }
                },
            ))
            activated.await()
            assertEquals(listOf(rowA), assertIs<InitialValuesUpdate<SimpleMarykModel>>(events.receive()).values)
            actions.send(FlowUpdate(Update.Change(target, keyTarget, 10uL, emptyList()), 1))
            reachedRead.await()
            if (scenario == Scenario.LaterDeletes) {
                actions.send(FlowUpdate(Update.Deletion(model, keyB, 19uL, true), 2))
                actions.send(FlowUpdate(Update.Deletion(model, keyA, 20uL, true), 3))
            } else if (scenario == Scenario.CoveredTarget) {
                actions.send(FlowUpdate(Update.Change(target, keyTarget, 20uL, emptyList()), 2))
            }
            val routed = CompletableDeferred<Unit>()
            actions.send(ReferencedViewFence(routed))
            routed.await()
            continueRead.complete(Unit)

            when (scenario) {
                Scenario.LaterDeletes -> {
                    assertEquals(RemovalUpdate(keyA, 20uL, HardDelete), withTimeout(1_000) { events.receive() })
                    assertEquals(2, reads)
                    assertNull(withTimeoutOrNull(1) { events.receive() }, "Stale refill escaped")
                }
                Scenario.CoveredTarget ->
                    assertEquals(RemovalUpdate(keyA, 20uL, NotInRange), withTimeout(1_000) { events.receive() })
                Scenario.Refill -> {
                    assertEquals(RemovalUpdate(keyA, 10uL, NotInRange), withTimeout(1_000) { events.receive() })
                    val refill = assertIs<AdditionUpdate<SimpleMarykModel>>(withTimeout(1_000) { events.receive() })
                    assertEquals(keyB, refill.key)
                    assertEquals(10uL, refill.version)
                    assertEquals(1, reads)
                }
            }
        } finally {
            collect.cancel()
            actions.close()
            actor.cancel()
            listener.close()
        }
    }
}
