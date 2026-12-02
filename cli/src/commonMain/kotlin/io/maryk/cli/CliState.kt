package io.maryk.cli

import kotlinx.coroutines.runBlocking
import maryk.datastore.shared.IsDataStore
import maryk.sql.SqlOptions
import maryk.sql.SqlSession
import maryk.datastore.shared.Transaction
import maryk.datastore.shared.runCatchingNonFatal

/**
 * Shared mutable state for the CLI session.
 *
 * Currently tracks which store, if any, the user is connected to.
 */
class CliState {
    private var activeConnection: StoreConnection? = null
    private var activeInteraction: ActiveInteraction? = null
    var isOneShotMode: Boolean = false
    internal var commandNoticeRenderer: ((List<String>) -> Unit)? = null
    internal var outputViewport: (() -> OutputViewport)? = null
    internal val isInteractiveSession: Boolean get() = commandNoticeRenderer != null
    var pendingSqlCommit: Transaction? = null
    var sqlSession: SqlSession? = null
    var sqlSessionOptions: SqlOptions? = null

    internal val hasActiveSqlTransaction: Boolean
        get() = sqlSession?.activeTransaction != null

    internal fun sqlRecordAccessRestriction(): String? = when {
        pendingSqlCommit != null -> "Resolve the pending SQL commit with `sql --resolve-commit` first."
        hasActiveSqlTransaction -> "Use SQL to access records while a SQL transaction is active, or finish it first."
        else -> null
    }

    val currentConnection: StoreConnection?
        get() = activeConnection

    val currentInteraction: CliInteraction?
        get() = activeInteraction?.interaction

    /**
     * Replace the current connection with [newConnection].
     *
     * @return The previously active connection, if any.
     */
    fun replaceConnection(newConnection: StoreConnection): StoreConnection? {
        val previous = this.activeConnection
        closeSqlSession()
        this.activeConnection = newConnection
        return previous
    }

    /**
     * Clear the current connection.
     *
     * @return The previously active connection, if any.
     */
    fun clearConnection(): StoreConnection? {
        val previous = this.activeConnection
        closeSqlSession()
        this.activeConnection = null
        return previous
    }

    internal fun closeConnectionForExit() {
        val connection = activeConnection
        activeConnection = null
        val sessionFailure = runCatching {
            // A submitted commit may still succeed, so only roll back unsubmitted work.
            if (pendingSqlCommit == null) closeSqlSession()
        }.exceptionOrNull()
        pendingSqlCommit = null
        sqlSession = null
        sqlSessionOptions = null
        val storeFailure = runCatching { connection?.close() }.exceptionOrNull()
        if (sessionFailure != null) {
            storeFailure?.let(sessionFailure::addSuppressed)
            throw sessionFailure
        }
        if (storeFailure != null) throw storeFailure
    }

    private fun closeSqlSession() {
        check(pendingSqlCommit == null) { "Resolve the pending SQL commit before changing connections" }
        runBlocking { sqlSession?.close() }
        sqlSession = null
        sqlSessionOptions = null
    }

    fun startInteraction(interaction: CliInteraction) {
        activeInteraction = ActiveInteraction(interaction)
    }

    fun hasActiveInteraction(): Boolean = activeInteraction != null

    fun clearInteraction() {
        activeInteraction = null
    }

    fun interactionIntroShown(): Boolean = activeInteraction?.introShown ?: false

    fun markInteractionIntroShown() {
        activeInteraction?.introShown = true
    }

    fun replaceInteraction(interaction: CliInteraction, showIntro: Boolean) {
        val holder = activeInteraction
        if (holder == null) {
            activeInteraction = ActiveInteraction(interaction, introShown = !showIntro)
        } else {
            holder.interaction = interaction
            holder.introShown = !showIntro
        }
    }

    private class ActiveInteraction(
        var interaction: CliInteraction,
        var introShown: Boolean = false,
    )
}

enum class StoreType(val displayName: String) {
    ROCKS_DB("RocksDB"),
    FOUNDATION_DB("FoundationDB"),
}

/**
 * Represents an active connection to a Maryk store.
 */
interface StoreConnection {
    val type: StoreType
    val dataStore: IsDataStore

    /**
     * Free any resources associated with this connection.
     */
    fun close()
}

data class RocksDbStoreConnection(
    val directory: String,
    override val dataStore: IsDataStore,
) : StoreConnection {
    override val type: StoreType = StoreType.ROCKS_DB

    override fun close() {
        runBlocking {
            dataStore.closeConnectionResources()
        }
    }
}

data class FoundationDbStoreConnection(
    val directoryPath: List<String>,
    val clusterFilePath: String?,
    override val dataStore: IsDataStore,
) : StoreConnection {
    override val type: StoreType = StoreType.FOUNDATION_DB

    override fun close() {
        runBlocking {
            dataStore.closeConnectionResources()
        }
    }
}

private suspend fun IsDataStore.closeConnectionResources() {
    val listenerFailure = runCatchingNonFatal { closeAllListeners() }.exceptionOrNull()
    val storeFailure = runCatchingNonFatal { close() }.exceptionOrNull()
    when {
        listenerFailure != null -> {
            storeFailure?.let(listenerFailure::addSuppressed)
            throw listenerFailure
        }
        storeFailure != null -> throw storeFailure
    }
}
