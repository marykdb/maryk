package maryk.contract

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import maryk.database.*
import maryk.service.ServiceMethod
import maryk.sync.Outcome
import maryk.sync.Replica

class Call<I, O>(
    val path: String, input: KSerializer<I>, output: KSerializer<O>, val access: Access
) : ServiceMethod<I, O>(input, output) {
    fun handle(body: String, execute: (I) -> O): String =
        encodeResponse(wire, execute(decodeRequest(wire, body)))

    suspend fun send(transport: Transport, data: I): O =
        decodeResponse(wire, transport.post(path, encodeRequest(wire, data)))
}

fun interface Transport {
    suspend fun post(path: String, body: String): String
}

class Routes<T : Any, V : Any> internal constructor(dataset: Dataset<T, V>) {
    val submit = Call(dataset.path + "/submit", Write.serializer(dataset.type), Outcome.serializer(), Access.Register)
    val changes = Call(dataset.path + "/changes", Cursor.serializer(), ListSerializer(Record.serializer(dataset.type)), Access.History)
    val summary = Call(dataset.path + "/summary", Key.serializer(dataset.type), dataset.summary.nullable, Access.Summary)
    val all = listOf(submit, changes, summary)
}

class Remote<T : Any, V : Any>(dataset: Dataset<T, V>, private val transport: Transport) {
    private val routes = dataset.routes
    suspend fun submit(write: Write<T>) = routes.submit.send(transport, write)
    suspend fun changes(cursor: Cursor) = routes.changes.send(transport, cursor)
    suspend fun summary(key: Key<T>) = routes.summary.send(transport, key)
    suspend fun sync(replica: Replica<T>) = replica.synchronize(::submit, ::changes)
}
