package maryk.service

class AccessDenied : IllegalStateException("Access denied")

/** Bind permission resolution on the server. Every invocation checks the current grant. */
class Policy<P : Any>(private val allows: (P) -> Boolean) {
    fun <I, O> operation(permission: P, execute: (I) -> O) = Operation<I, O> { input ->
        if (!allows(permission)) throw AccessDenied()
        execute(input)
    }
}

fun interface Operation<I, O> {
    operator fun invoke(input: I): O
}
