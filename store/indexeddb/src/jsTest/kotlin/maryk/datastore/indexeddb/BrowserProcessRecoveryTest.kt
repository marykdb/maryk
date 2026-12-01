package maryk.datastore.indexeddb

import kotlinx.coroutines.test.runTest
import maryk.core.models.key
import maryk.core.models.RootDataModel
import maryk.core.properties.definitions.string
import maryk.core.query.changes.Change
import maryk.core.query.changes.change
import maryk.core.query.orders.ascending
import maryk.core.query.pairs.with
import maryk.core.query.requests.add
import maryk.core.query.requests.change
import maryk.core.query.requests.get
import maryk.core.query.requests.scan
import maryk.core.query.responses.AtomicStatus
import maryk.core.query.responses.statuses.AddSuccess
import maryk.core.query.responses.statuses.ChangeSuccess
import maryk.datastore.shared.encryption.AesGcmHmacSha256EncryptionProvider
import maryk.datastore.test.StorageUpgradeFixture
import maryk.datastore.test.StorageUpgradeRecord
import maryk.test.models.SimpleMarykModel
import maryk.datastore.shared.executeAtomic
import maryk.datastore.test.AtomicInterruptionEncryptionProvider
import maryk.datastore.test.assertInterruptedAtomicState
import maryk.datastore.test.completeInterruptedAtomicOnce
import maryk.datastore.test.interruptedAtomicModels
import maryk.datastore.test.interruptedAtomicRequest
import maryk.datastore.test.interruptedAtomicVersion
import maryk.datastore.test.seedInterruptedAtomicRecords
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Invoked by the browser-process harness, which owns the disposable profile and kills Chrome. */
class BrowserProcessRecoveryTest {
    @Test
    fun browserProfileRecovery() = runTest(timeout = 2.minutes) {
        if (!js("typeof globalThis.armCrash === 'function'").unsafeCast<Boolean>()) return@runTest
        val phase = js("location.hash.slice(1)").unsafeCast<String>()
        if (phase == "seed-conversion" || phase == "conversion" || phase == "recover-conversion") {
            checkStorageConversion(phase)
            return@runTest
        }
        if (phase in setOf("seed-repair", "repair", "recover-repair")) {
            checkSecondaryIndexRepair(phase)
            return@runTest
        }
        require(phase in setOf("seed", "pending", "recover-pending", "committed", "recover-committed")) {
            "Unknown IndexedDB browser recovery phase: $phase"
        }
        val store = IndexedDbDataStore.open(
            "maryk-browser-process-recovery", interruptedAtomicModels,
            keepAllVersions = true, keepUpdateHistoryIndex = true,
            fieldEncryptionProvider = AtomicInterruptionEncryptionProvider(),
        )
        try {
            when (phase) {
                "seed" -> seedInterruptedAtomicRecords(store)
                "pending" -> {
                    js("globalThis.armCrash()")
                    store.executeAtomic(interruptedAtomicRequest())
                    error("Browser did not stop while the native transaction was pending")
                }
                "committed" -> {
                    val result = store.executeAtomic(interruptedAtomicRequest())
                    assertEquals(AtomicStatus.Committed, result.status)
                    val version = interruptedAtomicVersion(result).toString()
                    js("globalThis.committedBarrier(version)")
                    error("Browser did not stop after acknowledging the durable commit")
                }
                else -> {
                    val committed = phase == "recover-committed"
                    val recoveredVersion = if (committed) js("location.search.slice(1)").unsafeCast<String>().toULong() else null
                    assertInterruptedAtomicState(store, committed)
                    completeInterruptedAtomicOnce(store, recoveredVersion)
                }
            }
        } finally {
            store.close()
        }
    }
    private suspend fun checkStorageConversion(phase: String) {
        val database = "maryk-browser-process-conversion"
        when (phase) {
            "seed-conversion" -> {
                try {
                    StorageFormatUpgradeTest().verifyReleasedValuesAndIndexes(database) { fixture ->
                        val keys = fixture.keys.joinToString(",") { it.bytes.toHexString() }
                        val revision = fixture.version.toString()
                        js("localStorage.setItem('maryk-conversion-keys', keys)")
                        js("localStorage.setItem('maryk-conversion-revision', revision)")
                        throw SeededConversion()
                    }
                } catch (_: SeededConversion) {
                    return
                }
                error("The legacy fixture was not staged")
            }
            "conversion" -> {
                afterIndexedDbStorageFormatCheckpointForTests.value = { js("globalThis.conversionBarrier()") }
                IndexedDbDataStore.open(database, mapOf(2u to SimpleMarykModel),
                    keepAllVersions = true, keepUpdateHistoryIndex = true).close()
                error("Browser did not stop after the durable conversion checkpoint")
            }
            else -> {
                val fixture = StorageUpgradeFixture()
                fixture.keys = js("localStorage.getItem('maryk-conversion-keys')").unsafeCast<String>()
                    .split(",").map { StorageUpgradeRecord.key(it.hexToByteArray()) }
                fixture.version = js("localStorage.getItem('maryk-conversion-revision')").unsafeCast<String>().toULong()
                val store = IndexedDbDataStore.open(
                    database, mapOf(1u to StorageUpgradeRecord, 3u to EmptyEncryptedUpgradeModel),
                    keepAllVersions = true, keepUpdateHistoryIndex = true,
                    fieldEncryptionProvider = AesGcmHmacSha256EncryptionProvider(
                        ByteArray(32) { it.toByte() }, ByteArray(32) { (it + 32).toByte() },
                    ),
                )
                try { fixture.verify(store) } finally { store.close() }
            }
        }
    }

    private class SeededConversion : Exception()

    private suspend fun checkSecondaryIndexRepair(phase: String) {
        val model = RepairRecord
        val key = model.key(ByteArray(model.Meta.keyByteSize) { 1 })
        val store = IndexedDbDataStore.open(
            "maryk-browser-process-repair", mapOf(1u to model), keepAllVersions = true,
        )
        try {
            when (phase) {
                "seed-repair" -> {
                    val added = assertIs<AddSuccess<RepairRecord>>(store.execute(model.add(
                        key to model.create { rank with "before" },
                    )).statuses.single())
                    assertIs<ChangeSuccess<RepairRecord>>(store.execute(model.change(
                        key.change(Change(model.rank.ref() with "after")),
                    )).statuses.single())
                    val revision = added.version.toString()
                    js("localStorage.setItem('maryk-repair-revision', revision)")
                }
                "repair" -> {
                    val current = store.byteStore.scan("i:1").single().first
                    store.byteStore.delete("i:1", current)
                    assertEquals(1L, store.verifySecondaryIndexes(1u).missingCurrentEntries)
                    store.afterSecondaryIndexRepairFence = { js("globalThis.repairBarrier()") }
                    store.repairSecondaryIndexes(1u)
                    error("Browser did not stop after the repair fence")
                }
                else -> {
                    val revision = js("localStorage.getItem('maryk-repair-revision')").unsafeCast<String>().toULong()
                    val order = model.rank.ref().ascending()
                    assertTrue(store.verifySecondaryIndexes(1u).isComplete)
                    for ((version, expectedRank) in listOf(null to "after", revision to "before")) {
                        val primary = store.execute(model.get(key, toVersion = version)).values
                        assertEquals(expectedRank, primary.single().values[model.rank.ref()])
                        assertEquals(primary, store.execute(model.scan(order = order, toVersion = version)).values)
                    }
                }
            }
        } finally { store.close() }
    }
}

private object RepairRecord : RootDataModel<RepairRecord>(
    indexes = { listOf(RepairRecord.rank.ref()) },
) {
    val rank by string(1u)
}
