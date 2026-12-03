package maryk.datastore.remote

import maryk.datastore.shared.runCatchingNonFatal
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

actual fun defaultSshTunnelFactory(): SshTunnelFactory? = ProcessSshTunnelFactory

private object ProcessSshTunnelFactory : SshUnixSocketTunnelFactory {
    override fun openUnix(config: RemoteSshConfig, target: SshTarget): SshUnixSocketTunnel {
        val directory = Path.of("/tmp")
        require(Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            "Private SSH Unix sockets require a POSIX filesystem"
        }
        val ownedDirectory = Files.createTempDirectory(directory, "maryk-ssh-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val socket = ownedDirectory.resolve("forward.sock")
        try {
            require(socket.toString().encodeToByteArray().size <= 103) { "SSH Unix socket path is too long" }
            val process = ProcessBuilder(sshUnixTunnelCommand(config, target, socket.toString())).start()
            val diagnostics = SshDiagnostics()
            drainOutput(process.errorStream, diagnostics::append)
            val ready = AtomicBoolean()
            val confirmation = SshForwardConfirmation()
            drainOutput(process.inputStream) { bytes, count ->
                if (!ready.get() && (0 until count).any { confirmation.accept(bytes[it]) }) ready.set(true)
            }
            try {
                waitForSshForward(process, 0, diagnostics, ready)
                check(Files.exists(socket)) { "SSH did not create its private Unix socket" }
                return ProcessUnixSshTunnel(process, ownedDirectory, socket)
            } catch (error: Throwable) {
                destroyProcess(process)
                throw error
            }
        } catch (error: Throwable) {
            Files.deleteIfExists(socket)
            Files.deleteIfExists(ownedDirectory)
            throw error
        }
    }

    override fun open(config: RemoteSshConfig, target: SshTarget): SshTunnel {
        val localPort = config.localPort?.takeIf { it > 0 } ?: allocateLocalPort()
        if (config.localPort != null && !isLocalPortAvailable(localPort)) {
            throw IllegalStateException("SSH local port $localPort is already in use")
        }
        val process = ProcessBuilder(sshTunnelCommand(config, target, localPort)).start()

        val diagnostics = SshDiagnostics()
        drainOutput(process.errorStream, diagnostics::append)
        val ready = AtomicBoolean()
        val confirmation = SshForwardConfirmation()
        drainOutput(process.inputStream) { bytes, count ->
            if (!ready.get() && (0 until count).any { confirmation.accept(bytes[it]) }) ready.set(true)
        }
        try {
            waitForSshForward(process, localPort, diagnostics, ready)
        } catch (error: Throwable) {
            destroyProcess(process)
            throw error
        }

        return ProcessSshTunnel(process, localPort)
    }

    private fun allocateLocalPort(): Int = ServerSocket(0).use { it.localPort }

    private fun isLocalPortAvailable(port: Int): Boolean = runCatchingNonFatal {
        ServerSocket().use { socket ->
            socket.bind(InetSocketAddress("127.0.0.1", port))
        }
    }.isSuccess

    private fun drainOutput(stream: InputStream, onOutput: (ByteArray, Int) -> Unit) {
        Thread {
            runCatchingNonFatal {
                stream.use {
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = it.read(buffer)
                        if (count < 0) break
                        onOutput(buffer, count)
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun waitForSshForward(process: Process, localPort: Int, diagnostics: SshDiagnostics, ready: AtomicBoolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (!process.isAlive) {
                throw IllegalStateException("SSH tunnel process exited with code ${process.exitValue()}${diagnostics.suffix()}")
            }
            if (ready.get() && process.isAlive) return
            Thread.sleep(50)
        }
        throw IllegalStateException("SSH tunnel did not confirm local port $localPort within timeout${diagnostics.suffix()}")
    }
}

private class ProcessUnixSshTunnel(
    private val process: Process,
    private val directory: Path,
    private val socket: Path,
) : SshUnixSocketTunnel {
    override val localPort: Int = 0
    override val socketPath: String get() = socket.toString()
    override val isActive: Boolean get() = process.isAlive

    override fun close() {
        destroyProcess(process)
        Files.deleteIfExists(socket)
        Files.deleteIfExists(directory)
    }
}

internal class SshDiagnostics {
    private val output = StringBuilder()

    fun append(bytes: ByteArray, count: Int) = synchronized(output) {
        val remaining = maxDiagnosticsBytes - output.length
        if (remaining > 0) output.append(bytes.decodeToString(0, minOf(count, remaining)))
    }

    fun suffix(): String = synchronized(output) {
        output.toString()
            .replace(sshDiagnosticSecret, "\$1\$2<redacted>")
            .replace(sshDiagnosticWhitespace, " ")
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { ": $it" }
            ?: ""
    }
}

private const val maxDiagnosticsBytes = 4_096
private val sshDiagnosticSecret = Regex("(?i)\\b(password|passphrase|token|authorization)\\s*([=:])\\s*\\S+")
private val sshDiagnosticWhitespace = Regex("[\\r\\n\\t]+")

private class ProcessSshTunnel(
    private val process: Process,
    override val localPort: Int,
) : SshTunnel {
    override val isActive: Boolean
        get() = process.isAlive

    override fun close() {
        destroyProcess(process)
    }
}

private fun destroyProcess(process: Process) {
    process.destroy()
    try {
        process.waitFor(3, TimeUnit.SECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
    if (process.isAlive) {
        process.destroyForcibly()
        try {
            process.waitFor(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
