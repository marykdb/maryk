package maryk.datastore.remote

internal const val SSH_FORWARD_READY = "MARYK_SSH_FORWARD_READY"

internal fun sshTunnelCommand(config: RemoteSshConfig, target: SshTarget, localPort: Int): List<String> =
    sshTunnelCommand(config, "127.0.0.1:$localPort:${target.host.forSshForwarding()}:${target.port}")

internal fun sshUnixTunnelCommand(config: RemoteSshConfig, target: SshTarget, socketPath: String): List<String> =
    sshTunnelCommand(config, "$socketPath:${target.host.forSshForwarding()}:${target.port}")

private fun sshTunnelCommand(config: RemoteSshConfig, forwarding: String): List<String> = buildList {
    addAll(listOf(
        "ssh", "-N", "-T", "-S", "none",
        "-o", "ControlMaster=no",
        "-o", "ControlPersist=no",
        "-o", "ClearAllForwardings=no",
        "-o", "ExitOnForwardFailure=yes",
        "-o", "PermitLocalCommand=yes",
        // OpenSSH runs LocalCommand after setting up the local listener.
        "-o", "LocalCommand=echo $SSH_FORWARD_READY",
        "-L", forwarding,
    ))
    if (config.port != 22) addAll(listOf("-p", config.port.toString()))
    config.identityFile?.takeIf { it.isNotBlank() }?.let { addAll(listOf("-i", it)) }
    addAll(config.extraArgs)
    add("--")
    add(config.user?.takeIf { it.isNotBlank() }?.let { "$it@${config.host}" } ?: config.host)
}

private fun String.forSshForwarding(): String =
    if (':' in this && !startsWith("[")) "[$this]" else this

/** Match only a complete line from the SSH child's stdout, with bounded storage. */
internal class SshForwardConfirmation {
    private var matched = 0

    fun accept(byte: Byte): Boolean {
        val char = (byte.toInt() and 0xff).toChar()
        if (char == '\n') {
            val ready = matched == SSH_FORWARD_READY.length || matched == SSH_FORWARD_READY.length + 1
            matched = 0
            return ready
        }
        matched = when {
            matched in SSH_FORWARD_READY.indices && char == SSH_FORWARD_READY[matched] -> matched + 1
            matched == SSH_FORWARD_READY.length && char == '\r' -> matched + 1
            else -> -1
        }
        return false
    }
}
