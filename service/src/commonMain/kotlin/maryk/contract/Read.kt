package maryk.contract

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import maryk.service.ServiceMethod

/** A route with exactly one opaque identifier. Share its template with the server. */
class KeyedPath<K : Any>(val template: String, private val identifier: (K) -> String) {
    private val token = template.split('/').single { it.startsWith('{') }
    val parameter = token.removeSurrounding("{", "}")

    init {
        require(token.matches(Regex("\\{[a-zA-Z][a-zA-Z0-9_]*\\}")))
        require(template.replace(token, "key").matches(Regex("/[a-zA-Z0-9_-]+(/[a-zA-Z0-9_-]+)*")))
    }

    operator fun invoke(key: K): String {
        val value = identifier(key)
        require(value.matches(Regex("[a-zA-Z0-9_-]+"))) { "Invalid $parameter" }
        return template.replace(token, value)
    }
}

/** A typed read within an HTTP resource. A resource may itself be scoped. */
class Read<R : Any>(val path: String, result: KSerializer<R>) :
    ServiceMethod<Unit, R>(Unit.serializer(), result) {
    init {
        require(path.matches(Regex("/[a-zA-Z0-9_-]+(/[a-zA-Z0-9_-]+)*")))
    }

    suspend fun fetch(
        transport: ReadTransport,
        resource: String = "",
        json: Json = wire,
        query: List<Pair<String, String?>> = emptyList(),
    ): R {
        val url = buildString {
            append(resource)
            append(path)
            var separator = '?'
            for ((key, value) in query) {
                if (value == null) continue
                append(separator)
                appendEncoded(key)
                append('=')
                appendEncoded(value)
                separator = '&'
            }
        }
        return decodeResponse(json, transport.get(url))
    }
}

// Encode raw cursor and revision values once. Keep repeated parameters in order.
fun StringBuilder.appendEncoded(value: String) {
    for (byte in value.encodeToByteArray(throwOnInvalidSequence = true)) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~") append(c)
        else {
            append('%')
            append("0123456789ABCDEF"[n ushr 4])
            append("0123456789ABCDEF"[n and 15])
        }
    }
}

inline fun <reified R : Any> read(path: String) = Read(path, serializer<R>())

/** The platform transport checks the authenticated session and HTTP status before returning JSON. */
fun interface ReadTransport {
    suspend fun get(path: String): String
}
