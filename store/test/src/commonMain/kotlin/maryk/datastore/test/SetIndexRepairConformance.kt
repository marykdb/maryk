package maryk.datastore.test

import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import maryk.core.query.ValuesWithMetaData
import maryk.core.query.changes.Change
import maryk.core.query.changes.IsChange
import maryk.core.query.changes.ObjectSoftDeleteChange
import maryk.core.query.changes.SetChange
import maryk.core.query.changes.change
import maryk.core.query.filters.Equals
import maryk.core.query.orders.Order
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.delete
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.requests.scanUpdates
import maryk.core.query.responses.FetchByIndexScan
import maryk.core.query.responses.FetchByTableScan
import maryk.core.query.responses.TransactionStatus
import maryk.core.query.responses.updates.processUpdateResponse
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.core.query.responses.statuses.DeleteSuccess
import maryk.datastore.shared.IsDataStore
import maryk.datastore.shared.SecondaryIndexMaintenance
import maryk.datastore.shared.beginTransaction
import maryk.test.models.AnyValueSetIndexModel

suspend fun assertSetMemberDeletionInterval(
    store: IsDataStore,
    removeHistoryMarker: (suspend (reference: ByteArray, valueAndKey: ByteArray, revision: ULong) -> Unit)? = null,
) {
    val model = AnyValueSetIndexModel
    fun values(label: String, members: Set<String>) = model.create { name with label; setValues with members }
    val initial = values("target", setOf("a", "z"))
    val (other, target) = store.execute(model.add(values("other", setOf("m")), initial)).statuses
        .map { assertIs<AddSuccess<AnyValueSetIndexModel>>(it) }
    val index = model.ref { setValues.any() }

    suspend fun checkAt(version: ULong?, members: Set<String>) {
        val primary = store.execute(model.scan(order = Order.ascending, toVersion = version, allowTableScan = true)).values
        assertEquals(members, primary.single { it.key == target.key }.values { setValues })
        assertEquals(setOf("m"), primary.single { it.key == other.key }.values { setValues })
        val ordered = store.execute(model.scan(order = index.ascending(), toVersion = version))
        assertIs<FetchByIndexScan>(ordered.dataFetchType)
        assertEquals(primary.sortedBy { it.values { setValues }!!.min() }, ordered.values)
        val filtered = store.execute(model.scan(where = Equals(index with "a"), toVersion = version))
        assertIs<FetchByIndexScan>(filtered.dataFetchType)
        assertEquals(primary.filter { "a" in it.values { setValues }.orEmpty() }, filtered.values)
    }

    checkAt(null, setOf("a", "z"))
    val removed = assertIs<ChangeSuccess<AnyValueSetIndexModel>>(store.execute(model.change(
        target.key.change(Change(model.ref { setValues.item("a") } with null)),
    )).statuses.single()).version
    checkAt(null, setOf("z"))
    val insideGap = assertIs<ChangeSuccess<AnyValueSetIndexModel>>(store.execute(model.change(
        target.key.change(Change(model.ref { name } with "gap")),
    )).statuses.single()).version
    checkAt(null, setOf("z"))
    val restored = assertIs<ChangeSuccess<AnyValueSetIndexModel>>(store.execute(model.change(
        target.key.change(SetChange(model.ref { setValues }.change(addValues = setOf("a")))),
    )).statuses.single()).version

    suspend fun checkInterval() {
        checkAt(target.version, setOf("a", "z"))
        checkAt(removed, setOf("z"))
        checkAt(insideGap, setOf("z"))
        checkAt(restored, setOf("a", "z"))
        checkAt(null, setOf("a", "z"))
    }

    checkInterval()
    if (removeHistoryMarker != null) {
        val maintenance = assertIs<SecondaryIndexMaintenance>(store)
        val modelId = store.dataModelIdsByString.getValue(model.Meta.name)
        assertTrue(maintenance.verifySecondaryIndexes(modelId).isComplete)
        val valueAndKey = index.toStorageByteArraysForIndex(values("target", setOf("a")), target.key.bytes).single()
        removeHistoryMarker(index.referenceStorageByteArray.bytes, valueAndKey, removed)
        val report = maintenance.verifySecondaryIndexes(modelId)
        assertEquals(1L, report.missingHistoricalEntries)
        assertEquals(report, maintenance.repairSecondaryIndexes(modelId))
        assertTrue(maintenance.verifySecondaryIndexes(modelId).isComplete)
        checkInterval()
    }
}

suspend fun assertSecondaryIndexMutationAgreement(dataStore: IsDataStore) {
    val model = AnyValueSetIndexModel
    val index = model.ref { setValues.any() }
    val members = (1..9).map { "verify-$it" }
    fun values(label: String, set: Set<String>) = model.create { name with label; setValues with set }
    val (target, peer) = dataStore.execute(model.add(
        values("target", members.take(6).toSet()),
        values("peer", setOf(members[0], members[7])),
    )).statuses.map { assertIs<AddSuccess<AnyValueSetIndexModel>>(it) }
    val maintenance = dataStore as? SecondaryIndexMaintenance
    val modelId = dataStore.dataModelIdsByString.getValue(model.Meta.name)

    suspend fun compareToPrimary(version: ULong? = null) {
        val primary = dataStore.execute(model.get(target.key, peer.key, toVersion = version)).values
        for (member in members) {
            val indexed = dataStore.execute(model.scan(where = Equals(index with member), toVersion = version))
            assertIs<FetchByIndexScan>(indexed.dataFetchType)
            assertEquals(
                primary.filter { member in it.values { setValues }.orEmpty() }.associateBy { it.key },
                indexed.values.associateBy { it.key },
                "Membership for $member at version $version",
            )
            assertEquals(indexed.values.size, indexed.values.distinctBy { it.key }.size)
        }
        if (version == null && maintenance != null) {
            val check = maintenance.verifySecondaryIndexes(modelId)
            assertTrue(check.isComplete, check.toString())
        }
    }

    suspend fun applyAndCheck(vararg changes: IsChange): ULong {
        val status = dataStore.execute(model.change(target.key.change(*changes))).statuses.single()
        val revision = assertIs<ChangeSuccess<AnyValueSetIndexModel>>(status).version
        compareToPrimary()
        return revision
    }

    try {
        compareToPrimary()
        val replaced = applyAndCheck(Change(model.ref { setValues } with members.drop(3).toSet()))
        val removed = applyAndCheck(Change(model.ref { setValues.item(members[4]) } with null))
        val deleted = assertIs<DeleteSuccess<AnyValueSetIndexModel>>(
            dataStore.execute(model.delete(target.key)).statuses.single(),
        ).version
        compareToPrimary()
        val hidden = applyAndCheck(SetChange(model.ref { setValues }.change(addValues = setOf(members[1]))))
        val revived = applyAndCheck(ObjectSoftDeleteChange(false))
        val changedAndRevived = applyAndCheck(
            ObjectSoftDeleteChange(true),
            Change(model.ref { setValues } with setOf(members[2], members[8])),
            ObjectSoftDeleteChange(false),
        )
        if (dataStore.keepAllVersions) {
            for (version in listOf(target.version, replaced, removed, deleted, hidden, revived, changedAndRevived)) {
                compareToPrimary(version)
            }
        }

        assertIs<DeleteSuccess<AnyValueSetIndexModel>>(
            dataStore.execute(model.delete(target.key, hardDelete = true)).statuses.single(),
        )
        compareToPrimary()
        assertIs<AddSuccess<AnyValueSetIndexModel>>(
            dataStore.execute(model.add(target.key to values("replacement", setOf(members[0], members[5])))).statuses.single(),
        )
        compareToPrimary()
    } finally {
        dataStore.execute(model.delete(target.key, peer.key, hardDelete = true))
    }
}

suspend fun assertGeneratedSetHistoryMatchesPrimary(store: IsDataStore) {
    val model = AnyValueSetIndexModel
    val index = model.ref { setValues.any() }
    val members = listOf("history-a", "history-b", "history-c", "history-d")
    fun values(label: String, members: Set<String>) = model.create { name with label; setValues with members }

    for (seed in listOf(3, 17, 41)) {
        val random = Random(seed)
        val currentMembers = members.shuffled(random).take(2).toMutableSet()
        val (peer, target) = store.execute(model.add(
            values("peer", members.take(2).toSet()),
            values("original", currentMembers.toSet()),
        )).statuses.map { assertIs<AddSuccess<AnyValueSetIndexModel>>(it, "seed=$seed") }
        val revisions = mutableListOf("add" to maxOf(peer.version, target.version))
        val comparator = compareBy<ValuesWithMetaData<AnyValueSetIndexModel>> {
            it.values { setValues }.orEmpty().minOrNull()
        }.thenBy { it.key }
        val originalView = store.execute(model.scan(order = Order.ascending, allowTableScan = true)).values.sortedWith(comparator)

        suspend fun checkCatchUp(expected: Map<String, Set<String>>) {
            val primary = store.execute(model.scan(order = Order.ascending, allowTableScan = true)).values
            assertEquals(expected, primary.associate { it.values { name }!! to it.values { setValues }.orEmpty() }, "seed=$seed")
            val indexed = primary.filter { !it.values { setValues }.isNullOrEmpty() }.sortedWith(comparator)
            for (cache in listOf(emptyList(), originalView.takeLast(1), originalView)) {
                val updates = store.execute(model.scanUpdates(
                    order = index.ascending(), orderedKeys = cache.map { it.key },
                    fromVersion = revisions.first().second + 1uL,
                ))
                assertEquals(indexed, processUpdateResponse(updates, cache), "seed=$seed cached=${cache.map { it.key }}")
            }
        }

        suspend fun checkAt(step: String, revision: ULong?) {
            val context = "seed=$seed step=$step revision=$revision"
            val primary = store.execute(model.scan(
                order = Order.ascending, toVersion = revision, allowTableScan = true,
            ))
            assertIs<FetchByTableScan>(primary.dataFetchType, context)
            for (member in members) {
                val indexed = store.execute(model.scan(where = Equals(index with member), toVersion = revision))
                assertIs<FetchByIndexScan>(indexed.dataFetchType, "$context member=$member")
                assertEquals(
                    primary.values.filter { member in it.values { setValues }.orEmpty() }.sortedBy { it.key },
                    indexed.values.sortedBy { it.key },
                    "$context member=$member",
                )
            }
        }

        try {
            repeat(8) { step ->
                val member = members.random(random)
                val change = if (currentMembers.remove(member)) {
                    Change(model.ref { setValues.item(member) } with null)
                } else {
                    currentMembers.add(member)
                    SetChange(model.ref { setValues }.change(addValues = setOf(member)))
                }
                val request = model.change(target.key.change(change))
                val revision = if (step % 2 == 0) {
                    val tx = store.beginTransaction()
                    val point = tx.savepoint()
                    tx.execute(model.change(peer.key.change(Change(model.ref { name } with "discarded"))))
                    tx.rollbackTo(point)
                    tx.release(point)
                    val changedPeer = "peer-$step"
                    tx.execute(model.change(peer.key.change(Change(model.ref { name } with changedPeer))))
                    tx.execute(request)
                    val committed = tx.commit()
                    assertEquals(TransactionStatus.Committed, committed.status, "seed=$seed step=$step")
                    val primary = store.execute(model.get(target.key, peer.key)).values
                    assertEquals(changedPeer, primary[1].values { name })
                    primary[0].lastVersion
                } else {
                    assertIs<ChangeSuccess<AnyValueSetIndexModel>>(
                        store.execute(request).statuses.single(), "seed=$seed step=$step member=$member",
                    ).version
                }
                revisions += "toggle $step ($member)" to revision
                assertEquals(currentMembers, store.execute(model.get(target.key)).values.single().values { setValues })
                checkAt("live step $step", revision)
            }
            for ((step, revision) in revisions) checkAt(step, revision)

            val deleted = assertIs<DeleteSuccess<AnyValueSetIndexModel>>(
                store.execute(model.delete(target.key, hardDelete = true)).statuses.single(),
                "seed=$seed hard delete",
            )
            // Reuse the key with different memberships so the old index entries cannot stand in for the new ones.
            val replacement = assertIs<AddSuccess<AnyValueSetIndexModel>>(
                store.execute(model.add(target.key to values("replacement", members.toSet() - currentMembers)))
                    .statuses.single(),
                "seed=$seed key reuse",
            )
            (store as? SecondaryIndexMaintenance)?.let { assertTrue(it.repairSecondaryIndexes(1u).isComplete) }
            // Engines may erase or archive the old primary rows. Each index must agree with its own primary scan.
            for ((step, revision) in revisions) checkAt("$step after key reuse", revision)
            checkAt("hard delete", deleted.version)
            checkAt("replacement", replacement.version)
            checkAt("current", null)
            checkCatchUp(mapOf("peer-6" to members.take(2).toSet(), "replacement" to (members.toSet() - currentMembers)))
        } finally {
            store.execute(model.delete(target.key, peer.key, hardDelete = true))
        }
    }
}
