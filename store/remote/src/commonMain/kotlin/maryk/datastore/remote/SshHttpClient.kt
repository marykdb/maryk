package maryk.datastore.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.unixSocket

internal fun createSshHttpClient(socketPath: () -> String): HttpClient = HttpClient(CIO) {
    followRedirects = false
    engine {
        pipelining = false
        requestTimeout = 0
        endpoint.connectAttempts = 1
    }
    defaultRequest { unixSocket(socketPath()) }
}
