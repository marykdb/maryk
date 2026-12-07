package maryk.releasecompat

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import maryk.core.models.IsRootDataModel
import maryk.core.models.migration.MigrationConfiguration
import maryk.datastore.indexeddb.IndexedDbDataStore
import kotlin.js.unsafeCast
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class BrowserProbe {
    @Test
    fun releasedIndexedDbCompatibility() = runTest(timeout = 2.minutes) {
        val phase = js("location.hash.slice(1)").unsafeCast<String>()
        val storage = js("localStorage")
        val phased = phase.takeIf { it.startsWith("phased-") }?.let {
            PhasedMigration(it) { barrier ->
                js("globalThis.releaseUpgradeBarrier(barrier)")
                awaitCancellation()
            }
        }
        suspend fun open(
            model: IsRootDataModel,
            beforePublication: (suspend () -> Unit)? = null,
        ) = IndexedDbDataStore.open(
            databaseName = "maryk-release-compatibility",
            dataModelsById = mapOf(1u to model),
            keepAllVersions = true,
            migrationConfiguration = phased?.configuration() ?: MigrationConfiguration(),
            versionUpdateHandler = beforePublication?.let { action -> { _, _, _ -> action() } },
        )

        suspend fun <DM : ReleaseRecord<DM>> verifyUpgrade(model: DM, resume: Boolean) {
            val store = if (resume) open(model) else open(model) { error("Reopening repeated schema publication") }
            try {
                val revisions = Revisions.decode(storage.getItem("revisions").unsafeCast<String>())
                val allocation = if (resume) {
                    verify(store, model, revisions, newIndex = true)
                    allocateAfterUpgrade(store, model).also { storage.setItem("allocation", it.toString()) }
                } else {
                    storage.getItem("allocation").unsafeCast<String>().toULong()
                }
                verify(store, model, revisions, newIndex = true, nextAllocation = allocation)
            } finally {
                store.close()
            }
        }

        if (phased != null) {
            when (phased.action) {
                "resume" -> verifyUpgrade(PhasedUpgrade, resume = true)
                "reopen" -> verifyUpgrade(PhasedUpgrade, resume = false)
                else -> {
                    open(PhasedUpgrade).close()
                    error("Opening returned before the $phase barrier")
                }
            }
            return@runTest
        }
        when (phase) {
            "seed" -> {
                val store = open(Original)
                try {
                    storage.setItem("revisions", seed(store).encode())
                } finally {
                    store.close()
                }
                val reopened = open(Original)
                try {
                    verify(reopened, Original, Revisions.decode(storage.getItem("revisions").unsafeCast<String>()), newIndex = false)
                } finally {
                    reopened.close()
                }
            }
            "interrupt" -> {
                val store = open(Upgraded) {
                    js("globalThis.releaseUpgradeBarrier('publication')")
                    awaitCancellation()
                }
                store.close()
                error("Opening unexpectedly returned")
            }
            "resume" -> verifyUpgrade(Upgraded, resume = true)
            "reopen" -> verifyUpgrade(Upgraded, resume = false)
            else -> error("Unknown phase: $phase")
        }
    }
}
