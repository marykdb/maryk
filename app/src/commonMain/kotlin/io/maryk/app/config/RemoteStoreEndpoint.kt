package io.maryk.app.config

internal data class RemoteStoreEndpoint(val host: String, val secure: Boolean) {
    val suggestedSshHost: String?
        get() = host.takeUnless {
            it.equals("localhost", ignoreCase = true) || it.equals("localhost.", ignoreCase = true) ||
                it.startsWith("127.") || it == "::1" || it == "0.0.0.0" || it == "::"
        }
}

internal expect fun parseRemoteStoreEndpoint(value: String): RemoteStoreEndpoint

internal fun remoteStoreEndpoint(value: String, useSsh: Boolean): RemoteStoreEndpoint {
    val endpoint = parseRemoteStoreEndpoint(value)
    require(!endpoint.secure || !useSsh) { "Use an HTTP destination for the SSH tunnel, or connect directly to an HTTPS URL." }
    return endpoint
}
