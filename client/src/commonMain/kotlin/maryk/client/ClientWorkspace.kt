package maryk.client

import maryk.contract.Access
import maryk.contract.Dataset
import maryk.contract.Transport
import maryk.database.Document
import maryk.service.AccessDenied

/** Each declared channel participates in sync and revocation. A summary client never opens a replica. */
open class ClientWorkspace(
    private val transport: Transport,
    private val storage: (String) -> Document,
    private val allows: (Dataset<*, *>, Access) -> Boolean
) {
    private val registered = mutableMapOf<String, Channel<*, *>>()
    val channels: Collection<Channel<*, *>> get() = registered.values
    val pendingCount get() = channels.sumOf { it.local.pendingCount }

    protected fun <T : Any, V : Any> channel(dataset: Dataset<T, V>): Channel<T, V> {
        if (!allows(dataset, Access.History)) throw AccessDenied()
        require(dataset.path !in registered) { "Duplicate channel ${dataset.path}" }
        return Channel(dataset, storage(dataset.path), transport) { permission -> allows(dataset, permission) }
            .also { registered[dataset.path] = it }
    }

    suspend fun sync() {
        try {
            for (channel in channels) channel.exchange()
        } catch (e: AccessDenied) {
            channels.forEach { it.local.lock() }
            throw e
        }
    }
}
