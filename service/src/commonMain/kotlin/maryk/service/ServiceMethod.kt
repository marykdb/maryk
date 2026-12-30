package maryk.service

import maryk.refs.View
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/** One pair of serializers for the service boundary and the remote client. */
open class ServiceMethod<I, O>(val input: KSerializer<I>, val output: KSerializer<O>) {
    fun decodeRequest(json: Json, body: String): I = json.decodeFromString(input, body)
    fun encodeResponse(json: Json, result: O): String = json.encodeToString(output, result)
    fun decodeResponse(json: Json, body: String): O = json.decodeFromString(output, body)
    fun encodeRequest(json: Json, data: I): String = json.encodeToString(input, data)
}

/** Resolve a value grant before loading and again before publication. Include the actor and scope in its equality. */
class ReadService<C, A : Any, S, V>(
    private val access: suspend (C) -> A?,
    private val load: suspend (A) -> S,
    private val view: View<S, V>,
    private val sameGrant: (A, A) -> Boolean = { before, after -> before == after },
) {
    companion object {
        /** The loader already returns the public result. Recheck its grant exactly as for a transformed view. */
        fun <C, A : Any, R> direct(
            access: suspend (C) -> A?,
            load: suspend (A) -> R,
            sameGrant: (A, A) -> Boolean = { before, after -> before == after },
        ): ReadService<C, A, R, R> = ReadService(access, load, View { it }, sameGrant)
    }

    suspend fun execute(
        context: C,
        beforeSend: suspend (A, V) -> Unit = { _, _ -> },
        respond: suspend (V) -> Unit
    ) {
        val grant = access(context) ?: return
        val result = view.project(load(grant))
        if (result != null) {
            val current = access(context) ?: return
            if (!sameGrant(grant, current)) throw AccessDenied()
            beforeSend(current, result)
        }
        respond(result)
    }
}

/**
 * Use [grant] for preparation and [commit] for the actual write. A denied check returns null
 * without calling the write or repeating preparation. Each invocation checks access again.
 */
class CommandGuard<A : Any> internal constructor(
    val grant: A,
    private val current: suspend () -> A?
) {
    suspend fun <R : Any> commit(write: suspend (A) -> R): R? {
        val confirmed = current() ?: return null
        return write(confirmed)
    }
}

/** Resolve a fresh grant before receiving the input. A rejected body never reaches the handler.
 * The domain handler remains responsible for authorization inside its write transaction.
 */
class CommandService<C, A : Any>(
    private val access: suspend C.() -> A?,
    private val sameGrant: (A, A) -> Boolean
) {
    constructor(access: suspend C.() -> A?) : this(access, { before, after -> before == after })

    suspend fun <I : Any> execute(
        context: C,
        receive: suspend C.() -> I?,
        handle: suspend (A, I) -> Unit
    ) = executeWithGrant(context, { receive() }, handle)

    /**
     * Decode a partial change against a previously authorized view. The handler receives the
     * rechecked grant. The domain must still check any revision used to prepare the change.
     */
    suspend fun <I : Any> executeWithGrant(
        context: C,
        receive: suspend C.(A) -> I?,
        handle: suspend (A, I) -> Unit
    ) {
        val grant = context.access() ?: return
        val input = context.receive(grant) ?: return
        val current = recheck(context, grant) ?: return
        handle(current, input)
    }

    /** Carry the checked grant across preparation without exposing the request context. */
    fun guard(context: C, grant: A): CommandGuard<A> =
        CommandGuard(grant) { recheck(context, grant) }

    /**
     * Pin a choice made under [grant], such as an author role. Confirm against fresh access.
     * Returning null from [confirm] means the denial has already been handled. Never substitute
     * another choice for the one used to prepare the write.
     */
    fun <S : Any> guard(
        context: C,
        grant: A,
        selected: S,
        confirm: suspend C.(A, S) -> S?
    ): CommandGuard<S> = CommandGuard(selected) {
        val current = recheck(context, grant) ?: return@CommandGuard null
        val confirmed = context.confirm(current, selected) ?: return@CommandGuard null
        if (confirmed != selected) throw AccessDenied()
        confirmed
    }

    /** Revalidate after an external preparation step, without repeating that step on denial. */
    suspend fun recheck(context: C, grant: A): A? {
        val current = context.access() ?: return null
        if (!sameGrant(grant, current)) throw AccessDenied()
        return current
    }
}
