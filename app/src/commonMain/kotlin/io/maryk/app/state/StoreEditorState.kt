package io.maryk.app.state

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.maryk.app.config.StoreDefinition
import io.maryk.app.config.StoreKind
import io.maryk.app.config.remoteStoreEndpoint
import maryk.datastore.shared.runCatchingNonFatal
import kotlin.random.Random

internal class StoreFieldIssue(val field: TextFieldState, val message: String) {
    private val invalidValue = field.text.toString()
    fun appliesTo(state: TextFieldState) = field === state && invalidValue == state.text.toString()
}

internal class StoreEditorState(
    private val editing: StoreDefinition?,
    private val initialKind: StoreKind,
) {
    val name = TextFieldState(editing?.name.orEmpty())
    private val locations = StoreKind.entries.associateWith { kind ->
        TextFieldState(editing?.takeIf { it.type == kind }?.directory.orEmpty())
    }
    val directory: TextFieldState get() = locations.getValue(type)
    val clusterFile = TextFieldState(editing?.clusterFile.orEmpty())
    val sshHost = TextFieldState(editing?.sshHost.orEmpty())
    val sshUser = TextFieldState(editing?.sshUser.orEmpty())
    val sshPort = TextFieldState(editing?.sshPort?.toString().orEmpty())
    val sshIdentityFile = TextFieldState(editing?.sshIdentityFile.orEmpty())
    val bearerTokenFile = TextFieldState(editing?.bearerTokenFile.orEmpty())
    private val initialUseSsh = editing != null && (
        !editing.sshHost.isNullOrBlank() || !editing.sshUser.isNullOrBlank() ||
            editing.sshPort != null || !editing.sshIdentityFile.isNullOrBlank()
        )
    var type by mutableStateOf(initialKind)
        private set
    var useSsh by mutableStateOf(initialUseSsh)
        private set
    var issue by mutableStateOf<StoreFieldIssue?>(null)
        private set

    fun selectType(kind: StoreKind) {
        if (type == kind) return
        type = kind
        issue = null
    }

    fun enableSsh(enabled: Boolean) {
        useSsh = enabled
        issue = null
        if (!enabled) return
        if (sshHost.text.isBlank()) {
            runCatchingNonFatal { remoteStoreEndpoint(directory.text.toString(), useSsh = true) }
                .getOrNull()?.suggestedSshHost?.let(sshHost::setTextAndPlaceCursorAtEnd)
        }
        if (sshPort.text.isBlank()) sshPort.setTextAndPlaceCursorAtEnd("22")
    }

    fun hasChanges(): Boolean {
        val sshChanged = useSsh != initialUseSsh || useSsh && (
            sshHost.text.toString() != editing?.sshHost.orEmpty() ||
                sshUser.text.toString() != editing?.sshUser.orEmpty() ||
                sshPort.text.toString() != editing?.sshPort?.toString().orEmpty() ||
                sshIdentityFile.text.toString() != editing?.sshIdentityFile.orEmpty()
            )
        return name.text.toString() != editing?.name.orEmpty() ||
            type != initialKind ||
            locations.any { (kind, field) ->
                field.text.toString() != editing?.takeIf { it.type == kind }?.directory.orEmpty()
            } ||
            clusterFile.text.toString() != editing?.clusterFile.orEmpty() ||
            bearerTokenFile.text.toString() != editing?.bearerTokenFile.orEmpty() ||
            sshChanged
    }

    fun validatedStore(): StoreDefinition? {
        issue = null
        val title = name.text.toString().trim()
        if (title.isEmpty()) return invalid(name, "Enter a name for this connection.")
        val path = directory.text.toString()
        val location = if (type == StoreKind.ROCKS_DB) path else path.trim()
        val ssh = type == StoreKind.REMOTE && useSsh
        when (type) {
            StoreKind.ROCKS_DB -> if (location.isBlank()) {
                return invalid(directory, "Choose the directory containing the RocksDB files.")
            }
            StoreKind.FOUNDATION_DB -> if (location.none { it != '/' && !it.isWhitespace() }) {
                return invalid(directory, "Enter a directory path in the cluster.")
            }
            StoreKind.REMOTE -> {
                if (location.isBlank()) return invalid(directory, "Enter the Maryk server URL.")
                val failure = runCatchingNonFatal { remoteStoreEndpoint(location, ssh) }.exceptionOrNull()
                if (failure != null) return invalid(directory, failure.message ?: "Check the server URL.")
            }
        }
        val host = sshHost.text.toString().trim()
        if (ssh && host.isBlank()) return invalid(sshHost, "Enter the host for the SSH tunnel.")
        val port = sshPort.text.toString().trim()
        val portNumber = if (ssh && port.isNotEmpty()) {
            port.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: return invalid(sshPort, "Enter a number between 1 and 65535, or leave it blank for port 22.")
        } else null

        return StoreDefinition(
            id = editing?.id ?: generateStoreId(),
            name = title,
            type = type,
            directory = location,
            clusterFile = if (type == StoreKind.FOUNDATION_DB) clusterFile.text.toString().ifBlank { null } else null,
            sshHost = if (ssh) host else null,
            sshUser = if (ssh) sshUser.text.toString().trim().ifBlank { null } else null,
            sshPort = portNumber,
            // Keep the legacy setting when editing an existing SSH connection.
            sshLocalPort = if (ssh) editing?.sshLocalPort else null,
            sshIdentityFile = if (ssh) sshIdentityFile.text.toString().ifBlank { null } else null,
            bearerTokenFile = if (type == StoreKind.REMOTE) bearerTokenFile.text.toString().ifBlank { null } else null,
        )
    }

    private fun invalid(field: TextFieldState, message: String): StoreDefinition? {
        issue = StoreFieldIssue(field, message)
        return null
    }
}

private fun generateStoreId(): String {
    val bytes = ByteArray(8)
    repeat(bytes.size) { idx ->
        bytes[idx] = Random.nextInt(0, 256).toByte()
    }
    return bytes.joinToString(separator = "") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}
