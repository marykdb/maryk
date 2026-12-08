package maryk.datastore.remote

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** A loopback HTTP/1.1 proxy for the real Remote protocol used by these integration tests. */
internal class LoopbackRemoteFaultProxy(private val originPort: Int) : AutoCloseable {
    private val listener = ServerSocket().apply {
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    }
    private val workers = Executors.newCachedThreadPool { work ->
        Thread(work, "maryk-loopback-fault-proxy").apply { isDaemon = true }
    }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val errors = ConcurrentLinkedQueue<Throwable>()
    private val nextExecute = AtomicReference<ExecuteProbe?>()
    private val dropBeforeExecute = AtomicReference<CompletableDeferred<ByteArray>?>()
    private val nextSuccessfulExecute = AtomicReference<SuccessfulExecuteProbe?>()
    private val flowCuts = ConcurrentHashMap<Int, FlowCut>()
    private val flowBarriers = ConcurrentHashMap<Int, FlowBarrier>()
    private val flowRequests = AtomicInteger()

    val baseUrl: String get() = "http://127.0.0.1:${listener.localPort}"
    val flowConnectionCount: Int get() = flowRequests.get()

    init {
        workers.execute {
            while (!listener.isClosed) {
                val socket = try {
                    listener.accept()
                } catch (error: IOException) {
                    if (!listener.isClosed) errors.add(error)
                    break
                }
                sockets.add(socket)
                try {
                    workers.execute {
                        try {
                            socket.use(::forward)
                        } catch (error: Exception) {
                            if (!listener.isClosed) errors.add(error)
                        } finally {
                            sockets.remove(socket)
                        }
                    }
                } catch (error: RejectedExecutionException) {
                    sockets.remove(socket)
                    socket.close()
                    if (!listener.isClosed) errors.add(error)
                }
            }
        }
    }

    fun observeNextExecute(dropResponse: Boolean, path: String = RemoteStoreProtocol.executePath): Deferred<ByteArray> {
        val probe = ExecuteProbe(path, dropResponse)
        check(nextExecute.compareAndSet(null, probe))
        return probe.response
    }

    fun dropNextExecuteBeforeForwarding(): Deferred<ByteArray> {
        val request = CompletableDeferred<ByteArray>()
        check(dropBeforeExecute.compareAndSet(null, request))
        return request
    }

    fun observeNextSuccessfulExecute(path: String = RemoteStoreProtocol.executePath): Deferred<ByteArray> {
        val probe = SuccessfulExecuteProbe(path)
        check(nextSuccessfulExecute.compareAndSet(null, probe))
        return probe.response
    }

    fun truncateNextFlowFrame(connection: Int = 1, afterFrames: Int = 0, holdCut: Boolean = false): Deferred<Int> {
        val cut = FlowCut(afterFrames, holdCut)
        check(flowCuts.putIfAbsent(connection, cut) == null)
        return cut.reached
    }

    fun allowFlowCut(connection: Int) = flowCuts.getValue(connection).release.countDown()

    fun holdFlowConnection(connection: Int): Deferred<Unit> {
        val barrier = FlowBarrier()
        check(flowBarriers.putIfAbsent(connection, barrier) == null)
        return barrier.reached
    }

    fun allowFlowConnection(connection: Int) = flowBarriers.getValue(connection).release.countDown()

    fun verifyForwarding() {
        errors.peek()?.let { throw AssertionError("Fault proxy could not forward a request", it) }
    }

    private fun forward(socket: Socket) {
        socket.soTimeout = proxyTimeoutMillis
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = input.readHttpLine() ?: return
        val (method, target) = requestLine.split(' ', limit = 3)
        check(target.startsWith('/') && !target.startsWith("//"))
        val headers = readHeaders(input)
        check(headers.none { it.first.equals("Transfer-Encoding", ignoreCase = true) })
        val length = headers.firstOrNull { it.first.equals("Content-Length", ignoreCase = true) }
            ?.second?.toInt() ?: 0
        check(length in 0..maxBodyBytes)
        val body = input.readExactly(length)
        val path = target.substringBefore('?')
        val flowConnection = if (path == RemoteStoreProtocol.flowPath) flowRequests.incrementAndGet() else 0
        flowBarriers[flowConnection]?.let { barrier ->
            barrier.reached.complete(Unit)
            check(barrier.release.await(proxyTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)) {
                "Timed out at the flow reconnect barrier"
            }
        }
        if (path == RemoteStoreProtocol.executePath) {
            dropBeforeExecute.getAndSet(null)?.let {
                it.complete(body)
                socket.setSoLinger(true, 0)
                return
            }
        }
        val probe = nextExecute.get()?.takeIf { it.path == path && nextExecute.compareAndSet(it, null) }
        val upstream = URI("http://127.0.0.1:$originPort$target").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            upstream.requestMethod = method
            upstream.connectTimeout = proxyTimeoutMillis
            upstream.readTimeout = proxyTimeoutMillis
            upstream.instanceFollowRedirects = false
            upstream.setRequestProperty("Connection", "close")
            for ((name, value) in headers) {
                if (name.lowercase() !in omittedRequestHeaders) upstream.addRequestProperty(name, value)
            }
            if (method == "POST") {
                upstream.doOutput = true
                upstream.setFixedLengthStreamingMode(length)
                upstream.outputStream.use { it.write(body) }
            }
            val status = upstream.responseCode
            val response = if (status >= 400) upstream.errorStream else upstream.inputStream
            response?.use { source ->
                if (flowConnection != 0 && status == 200) {
                    val output = socket.getOutputStream()
                    writeHeaders(output, upstream, "Transfer-Encoding: chunked")
                    try {
                        forwardFlow(source.buffered(), output, socket, flowConnection)
                    } catch (error: IOException) {
                        // A real flow collector can close its side without waiting for the origin.
                        if (flowCuts[flowConnection]?.reached?.isCompleted == false) throw error
                    }
                } else {
                    val bytes = source.readNBytes(maxBodyBytes + 1)
                    check(bytes.size <= maxBodyBytes)
                    probe?.response?.complete(bytes)
                    if (status in 200..299) {
                        val success = nextSuccessfulExecute.get()
                        if (success?.path == path && nextSuccessfulExecute.compareAndSet(success, null)) {
                            success.response.complete(bytes)
                        }
                    }
                    if (probe?.dropResponse == true) {
                        socket.setSoLinger(true, 0)
                    } else {
                        val output = socket.getOutputStream()
                        writeHeaders(output, upstream, "Content-Length: ${bytes.size}")
                        output.write(bytes)
                        output.flush()
                    }
                }
            } ?: writeHeaders(socket.getOutputStream(), upstream, "Content-Length: 0")
        } catch (error: Exception) {
            probe?.response?.completeExceptionally(error)
            throw error
        } finally {
            upstream.disconnect()
        }
    }

    private fun forwardFlow(input: BufferedInputStream, output: OutputStream, socket: Socket, connection: Int) {
        var forwardedFrames = 0
        while (!socket.isClosed) {
            val header = input.readNBytes(Int.SIZE_BYTES)
            if (header.isEmpty()) {
                output.write("0\r\n\r\n".encodeToByteArray())
                output.flush()
                return
            }
            val length = checkNotNull(RemoteStoreCodec.readLengthPrefix(header, 0)).length
            check(length in 0..maxBodyBytes)
            val frame = input.readExactly(length)
            val cut = flowCuts[connection]
            if (length > 1 && cut != null && forwardedFrames >= cut.afterFrames) {
                check(cut.release.await(proxyTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)) {
                    "Timed out waiting for the client to apply complete flow frames"
                }
                // Finish the HTTP chunk so the client receives the incomplete Maryk frame before EOF.
                output.writeChunk(header + frame[0])
                socket.shutdownOutput()
                cut.reached.complete(length)
                return
            }
            output.writeChunk(header + frame)
            if (length > 0) forwardedFrames++
        }
    }

    private fun writeHeaders(output: OutputStream, upstream: HttpURLConnection, bodyHeader: String) {
        output.write(buildString {
            append("HTTP/1.1 ${upstream.responseCode} ${upstream.responseMessage}\r\n")
            for ((name, values) in upstream.headerFields) {
                if (name != null && name.lowercase() !in omittedResponseHeaders) {
                    for (value in values) append("$name: $value\r\n")
                }
            }
            append("Connection: close\r\n$bodyHeader\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun OutputStream.writeChunk(bytes: ByteArray) {
        write("${bytes.size.toString(16)}\r\n".encodeToByteArray())
        write(bytes)
        write("\r\n".encodeToByteArray())
        flush()
    }

    private fun readHeaders(input: BufferedInputStream): List<Pair<String, String>> = buildList {
        while (true) {
            val line = checkNotNull(input.readHttpLine())
            if (line.isEmpty()) break
            val (name, value) = line.split(':', limit = 2)
            add(name to value.trim())
        }
    }

    private fun BufferedInputStream.readHttpLine(): String? {
        val line = ByteArrayOutputStream()
        while (line.size() < 8_192) {
            val byte = read()
            if (byte == -1) {
                check(line.size() == 0)
                return null
            }
            if (byte == '\n'.code) return line.toString(Charsets.ISO_8859_1).removeSuffix("\r")
            line.write(byte)
        }
        error("HTTP test header exceeded line limit")
    }

    private fun InputStream.readExactly(length: Int): ByteArray =
        readNBytes(length).also { check(it.size == length) { "HTTP body closed after ${it.size} of $length bytes" } }

    override fun close() {
        listener.close()
        for (cut in flowCuts.values) cut.release.countDown()
        for (barrier in flowBarriers.values) barrier.release.countDown()
        for (socket in sockets) socket.close()
        workers.shutdownNow()
    }

    private class SuccessfulExecuteProbe(val path: String) {
        val response = CompletableDeferred<ByteArray>()
    }

    private class ExecuteProbe(val path: String, val dropResponse: Boolean) {
        val response = CompletableDeferred<ByteArray>()
    }

    private class FlowCut(val afterFrames: Int, hold: Boolean) {
        val reached = CompletableDeferred<Int>()
        val release = CountDownLatch(if (hold) 1 else 0)
    }

    private class FlowBarrier {
        val reached = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
    }

    private companion object {
        const val proxyTimeoutMillis = 20_000
        const val maxBodyBytes = 1024 * 1024
        val omittedResponseHeaders = setOf("connection", "content-length", "transfer-encoding", "keep-alive")
        val omittedRequestHeaders = omittedResponseHeaders + setOf("host", "expect")
    }
}
