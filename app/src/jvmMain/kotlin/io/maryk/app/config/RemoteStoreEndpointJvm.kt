package io.maryk.app.config

import java.net.URI
import java.net.URISyntaxException

internal actual fun parseRemoteStoreEndpoint(value: String): RemoteStoreEndpoint {
    require(value.isNotBlank()) { "Remote URL is required." }
    val url = try {
        URI(value.trim())
    } catch (_: URISyntaxException) {
        throw IllegalArgumentException("Enter a valid remote URL.")
    }
    val scheme = url.scheme.orEmpty().lowercase()
    require(scheme == "http" || scheme == "https") { "Use an http:// or https:// remote URL." }
    require(url.rawUserInfo == null) { "Remove the credentials from the remote URL." }
    require(url.rawQuery == null && url.rawFragment == null) { "Remove the query or fragment from the remote URL." }
    val host = requireNotNull(url.host) { "Enter a valid remote host and port." }
    require(url.port in 1..65535 || url.port == -1 && url.rawAuthority?.endsWith(':') != true) {
        "Remote port must be between 1 and 65535."
    }
    return RemoteStoreEndpoint(host.removeSurrounding("[", "]"), secure = scheme == "https")
}
