package maryk.client

import maryk.InvalidRecord
import maryk.service.AccessDenied
import maryk.contract.Dataset
import maryk.contract.Access
import maryk.contract.Remote
import maryk.contract.Transport
import maryk.database.*
import maryk.sync.Outcome
import maryk.sync.DeviceCodec
import maryk.sync.Replica
import kotlin.uuid.Uuid

/** A typed offline queue with the same transition checks as the server. */
class Channel<T : Any, V : Any>(
    private val dataset: Dataset<T, V>,
    document: Document,
    transport: Transport,
    private val allows: (Access) -> Boolean
) {
    constructor(dataset: Dataset<T, V>, document: Document, transport: Transport, canRegister: Boolean = true) :
        this(dataset, document, transport, { it != Access.Register || canRegister })

    private val replica = Replica(DeviceCodec(dataset.source), document, { allows(Access.History) }, { allows(Access.Register) })
    val local get() = replica
    val canRegister get() = allows(Access.History) && allows(Access.Register)
    private val remote = Remote(dataset, transport)
    var results: Map<RequestId, Outcome> = emptyMap()
        private set

    fun stage(value: T, previous: Record<T>? = null) {
        requireHistory()
        if (!canRegister) throw AccessDenied()
        val issues = dataset.issues(previous?.value, value)
        if (issues.isNotEmpty()) throw InvalidRecord(issues)
        local.enqueue(Write(
            RequestId(Uuid.random().toString()),
            previous?.key ?: Key(Uuid.random().toString()),
            previous?.revision ?: Revision.New,
            value
        ))
    }

    private fun requireHistory() {
        if (!allows(Access.History)) {
            replica.lock()
            throw AccessDenied()
        }
    }

    suspend fun exchange() {
        requireHistory()
        results = remote.sync(replica)
    }
}
