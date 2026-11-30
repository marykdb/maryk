package maryk.releasecompat

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import maryk.core.models.IsRootDataModel
import maryk.datastore.indexeddb.IndexedDbDataStore
import kotlin.js.unsafeCast
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

class BrowserProbe {
    @Test
    fun releasedIndexedDbCompatibility() = runTest(timeout = 2.minutes) {
        val phase = js("location.hash.slice(1)").unsafeCast<String>()
        val storage = js("localStorage")
        suspend fun open(
            model: IsRootDataModel,
            beforePublication: (suspend () -> Unit)? = null,
        ) = IndexedDbDataStore.open(
            databaseName = "maryk-release-compatibility",
            dataModelsById = mapOf(1u to model),
            keepAllVersions = true,
            versionUpdateHandler = beforePublication?.let { action -> { _, _, _ -> action() } },
        )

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
                    js("globalThis.releaseUpgradeBarrier()")
                    awaitCancellation()
                }
                store.close()
                error("Opening unexpectedly returned")
            }
            "resume", "reopen" -> {
                val store = if (phase == "resume") open(Upgraded) else open(Upgraded) {
                    error("Reopening repeated schema publication")
                }
                try {
                    val revisions = Revisions.decode(storage.getItem("revisions").unsafeCast<String>())
                    val allocation = if (phase == "resume") {
                        verify(store, Upgraded, revisions, newIndex = true)
                        allocateAfterUpgrade(store).also { storage.setItem("allocation", it.toString()) }
                    } else {
                        storage.getItem("allocation").unsafeCast<String>().toULong()
                    }
                    verify(store, Upgraded, revisions, newIndex = true, nextAllocation = allocation)
                } finally {
                    store.close()
                }
            }
            else -> error("Unknown phase: $phase")
        }
    }
}
