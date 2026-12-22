package maryk.datastore.foundationdb

import maryk.foundationdb.Transaction
import maryk.core.exceptions.RequestException
import maryk.core.properties.types.Bytes
import maryk.datastore.shared.DeferredReadSnapshot
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * A request kept its FoundationDB snapshot longer than the supported MVCC window.
 * Retry a grouped snapshot from the start. For independent reads, reduce the page size.
 */
class FoundationDBSnapshotExpiredException : RequestException(
    "FoundationDB read snapshot expired; retry the complete snapshot with less work",
)

internal class FoundationDBReadContext(
    readVersion: Long? = null,
    val transaction: Transaction? = null,
    private var startedAt: TimeMark = TimeSource.Monotonic.markNow(),
    val readBudget: FoundationDBReadBudget,
    private val readVersionSource: (() -> Long)? = null,
    val retainImplicitSnapshot: Boolean = true,
    val expectedStateBackupRevision: Bytes? = null,
) : DeferredReadSnapshot {
    var referencedModelIds: Set<UInt> = emptySet()

    var pinnedReadVersion: Long? = readVersion
        private set

    val readVersion: Long
        get() = pinnedReadVersion ?: requireNotNull(readVersionSource).invoke().also(::pinReadVersion)

    fun pinReadVersion(version: Long) {
        check(pinnedReadVersion == null || pinnedReadVersion == version) { "Read snapshot changed within one request" }
        pinnedReadVersion = version
    }

    override fun captureSnapshot() { readVersion }

    /** Start the MVCC deadline after preparation which used its own short transactions. */
    fun startDeferredSnapshotDeadline() {
        if (pinnedReadVersion == null && transaction == null) startedAt = TimeSource.Monotonic.markNow()
    }

    fun requireUsable() {
        if (startedAt.elapsedNow() >= maxSnapshotAge) {
            throw FoundationDBSnapshotExpiredException()
        }
    }

    private companion object {
        val maxSnapshotAge = 4.seconds
    }
}
