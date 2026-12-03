package maryk.datastore.remote

import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.concurrent.thread

/** Local forwarding fixture for connection and reconnect tests. */
internal class TestUnixSshTunnel(
    private val targetPort: Int,
    override val isActive: Boolean = true,
    private val onClose: () -> Unit = {},
) : SshUnixSocketTunnel {
    private val directory = Files.createTempDirectory(Path.of("/tmp"), "maryk-test-ssh-",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    private val socket = directory.resolve("forward.sock")
    private val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
        bind(UnixDomainSocketAddress.of(socket))
    }
    override val socketPath: String = socket.toString()
    override val localPort: Int = 0
    private val workers = mutableListOf<Thread>()
    private val acceptor: Thread

    init {
        acceptor = thread(isDaemon = true, name = "maryk-test-unix-accept") {
            while (listener.isOpen) {
                val downstream = try { listener.accept() } catch (_: Exception) { break }
                workers += thread(isDaemon = true, name = "maryk-test-unix-forward") {
                    try {
                        Socket("127.0.0.1", targetPort).use { upstream ->
                            downstream.use { channel ->
                                val send = thread(isDaemon = true) {
                                    try { Channels.newInputStream(channel).copyTo(upstream.getOutputStream()) }
                                    catch (_: Exception) { /* Connection closed by peer. */ }
                                    try { upstream.shutdownOutput() }
                                    catch (_: Exception) { /* Connection already closed. */ }
                                }
                                upstream.getInputStream().copyTo(Channels.newOutputStream(channel))
                                send.join(1_000)
                            }
                        }
                    } catch (_: Exception) { /* Test transport was closed. */ }
                }
            }
        }
    }

    override fun close() {
        listener.close()
        Files.deleteIfExists(socket)
        Files.deleteIfExists(directory)
        acceptor.join(1_000)
        workers.forEach { it.join(100) }
        onClose()
    }
}

internal fun testUnixTunnelFactory(open: () -> SshUnixSocketTunnel): SshUnixSocketTunnelFactory =
    object : SshUnixSocketTunnelFactory {
        override fun open(config: RemoteSshConfig, target: SshTarget): SshTunnel =
            error("TCP forwarding is not used by RemoteDataStore")

        override fun openUnix(config: RemoteSshConfig, target: SshTarget): SshUnixSocketTunnel = open()
    }
