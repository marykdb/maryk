@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package maryk.datastore.remote

import maryk.datastore.remote.interop.maryk_spawnp
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cstr
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.F_OK
import platform.posix.EAGAIN
import platform.posix.ECHILD
import platform.posix.EINTR
import platform.posix.INADDR_ANY
import platform.posix.SO_REUSEADDR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SIGKILL
import platform.posix.SIGTERM
import platform.posix.WNOHANG
import platform.posix.bind
import platform.posix.access
import platform.posix.close
import platform.posix.errno
import platform.posix.getsockname
import platform.posix.kill
import platform.posix.mkdtemp
import platform.posix.read
import platform.posix.rmdir
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.setsockopt
import platform.posix.strerror
import platform.posix.usleep
import platform.posix.unlink
import platform.posix.waitpid
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds

actual fun defaultSshTunnelFactory(): SshTunnelFactory? = PosixSshTunnelFactory

private object PosixSshTunnelFactory : SshUnixSocketTunnelFactory {
    override fun openUnix(config: RemoteSshConfig, target: SshTarget): SshUnixSocketTunnel {
        val directory = privateSocketDirectory()
        val socket = "$directory/forward.sock"
        try {
            require(socket.encodeToByteArray().size <= 103) { "SSH Unix socket path is too long" }
            val (pid, stdout) = spawnProcess(sshUnixTunnelCommand(config, target, socket))
            try {
                waitForSshForward(pid, stdout, 0)
                check(access(socket, F_OK) == 0) { "SSH did not create its private Unix socket" }
                return PosixUnixSshTunnel(pid, directory, socket)
            } catch (error: Throwable) {
                terminateProcess(pid)
                throw error
            } finally {
                close(stdout)
            }
        } catch (error: Throwable) {
            unlink(socket)
            rmdir(directory)
            throw error
        }
    }

    override fun open(config: RemoteSshConfig, target: SshTarget): SshTunnel {
        val localPort = config.localPort?.takeIf { it > 0 } ?: allocateLocalPort()
        if (config.localPort != null && !isLocalPortAvailable(localPort)) {
            throw IllegalStateException("SSH local port $localPort is already in use")
        }
        val (pid, stdout) = spawnProcess(sshTunnelCommand(config, target, localPort))
        try {
            waitForSshForward(pid, stdout, localPort)
        } catch (error: Throwable) {
            terminateProcess(pid)
            throw error
        } finally {
            close(stdout)
        }
        return PosixSshTunnel(pid, localPort)
    }

    private fun spawnProcess(command: List<String>): Pair<Int, Int> = memScoped {
        val pid = alloc<IntVar>()
        val stdout = alloc<IntVar>()
        val argv = allocArray<CPointerVar<ByteVar>>(command.size + 1)
        command.forEachIndexed { index, arg ->
            argv[index] = arg.cstr.ptr
        }
        argv[command.size] = null

        val result = maryk_spawnp(pid.ptr, argv, stdout.ptr)
        if (result != 0) {
            throw IllegalStateException("Failed to spawn ssh tunnel: ${strerror(result)?.toKString() ?: "errno $result"}")
        }
        pid.value to stdout.value
    }

    @OptIn(UnsafeNumber::class)
    private fun allocateLocalPort(): Int = memScoped {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        if (fd < 0) {
            throw IllegalStateException("Failed to open socket: ${errnoMessage()}")
        }
        try {
            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_port = 0u
            addr.sin_addr.s_addr = INADDR_ANY

            if (bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().toUInt()) != 0) {
                throw IllegalStateException("Failed to bind socket: ${errnoMessage()}")
            }

            val len = alloc<socklen_tVar>()
            len.value = sizeOf<sockaddr_in>().toUInt()
            if (getsockname(fd, addr.ptr.reinterpret(), len.ptr) != 0) {
                throw IllegalStateException("Failed to read socket name: ${errnoMessage()}")
            }
            portFromNetwork(addr.sin_port)
        } finally {
            close(fd)
        }
    }
}

private fun privateSocketDirectory(): String = memScoped {
    val template = "/tmp/maryk-ssh-XXXXXX"
    val buffer = allocArray<ByteVar>(template.length + 1)
    template.forEachIndexed { index, char -> buffer[index] = char.code.toByte() }
    buffer[template.length] = 0
    mkdtemp(buffer)?.toKString() ?: throw IllegalStateException("Could not create private SSH socket directory: ${errnoMessage()}")
}

private class PosixUnixSshTunnel(
    private val pid: Int,
    private val directory: String,
    override val socketPath: String,
) : SshUnixSocketTunnel {
    override val localPort: Int = 0
    override val isActive: Boolean get() = !hasExited(pid)

    override fun close() {
        terminateProcess(pid)
        unlink(socketPath)
        rmdir(directory)
    }
}

@OptIn(UnsafeNumber::class)
private fun waitForSshForward(pid: Int, stdout: Int, localPort: Int) = memScoped {
    val deadline = TimeSource.Monotonic.markNow() + 10.seconds
    val confirmation = SshForwardConfirmation()
    val buffer = allocArray<ByteVar>(4096)
    while (deadline.hasNotPassedNow()) {
        if (hasExited(pid)) {
            throw IllegalStateException("SSH tunnel process exited before confirming local port $localPort")
        }
        val count = read(stdout, buffer, 4096.convert()).toInt()
        if (count < 0 && errno != EAGAIN && errno != EINTR) {
            throw IllegalStateException("Could not read SSH tunnel confirmation: ${errnoMessage()}")
        }
        for (index in 0 until count) {
            if (confirmation.accept(buffer[index]) && !hasExited(pid)) return@memScoped
        }
        usleep(50_000u)
    }
    throw IllegalStateException("SSH tunnel did not confirm local port $localPort within timeout")
}

private fun hasExited(pid: Int): Boolean = memScoped {
    val status = alloc<IntVar>()
    val result = waitpid(pid, status.ptr, WNOHANG)
    result == pid || (result < 0 && errno == ECHILD)
}

@OptIn(UnsafeNumber::class)
private fun isLocalPortAvailable(localPort: Int): Boolean = memScoped {
    val fd = socket(AF_INET, SOCK_STREAM, 0)
    if (fd < 0) return@memScoped false
    try {
        val reuseAddress = alloc<IntVar>()
        reuseAddress.value = 1
        if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, reuseAddress.ptr, sizeOf<IntVar>().convert()) != 0) {
            return@memScoped false
        }
        val addr = alloc<sockaddr_in>()
        addr.sin_family = AF_INET.convert()
        addr.sin_port = portToNetwork(localPort)
        addr.sin_addr.s_addr = INADDR_ANY
        bind(fd, addr.ptr.reinterpret(), sizeOf<sockaddr_in>().toUInt()) == 0
    } finally {
        close(fd)
    }
}

private class PosixSshTunnel(
    private val pid: Int,
    override val localPort: Int,
) : SshTunnel {
    override val isActive: Boolean
        get() = !hasExited(pid)

    override fun close() {
        terminateProcess(pid)
    }
}

private fun terminateProcess(pid: Int) {
    if (pid <= 0) return
    if (waitForExit(pid, 1, 0u)) return
    kill(pid, SIGTERM)
    if (!waitForExit(pid, 20, 50_000u)) {
        kill(pid, SIGKILL)
        waitForExit(pid, 5, 50_000u)
    }
}

private fun waitForExit(pid: Int, attempts: Int, sleepMicros: UInt): Boolean {
    memScoped {
        val status = alloc<IntVar>()
        repeat(attempts) {
            val result = waitpid(pid, status.ptr, WNOHANG)
            if (result == pid || (result < 0 && errno == ECHILD)) return true
            if (result < 0 && errno != EINTR) return false
            usleep(sleepMicros)
        }
    }
    return false
}

private fun errnoMessage(): String = strerror(errno)?.toKString() ?: "errno $errno"

private fun portFromNetwork(port: UShort): Int {
    val value = port.toInt() and 0xFFFF
    return ((value and 0xFF) shl 8) or ((value ushr 8) and 0xFF)
}

private fun portToNetwork(port: Int): UShort {
    val value = port and 0xFFFF
    return (((value and 0xFF) shl 8) or ((value ushr 8) and 0xFF)).toUShort()
}
