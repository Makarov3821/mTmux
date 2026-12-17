package dev.mtmux.orca

import dev.mtmux.core.SshStream
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake
import org.java_websocket.WebSocket
import org.java_websocket.framing.Framedata
import okio.Buffer
import okio.GzipSource
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** The SSH channel is already connected. Do not route a second TCP connection through Android. */
private class ChannelSocket(private val stream: SshStream) : Socket() {
    override fun getInputStream() = stream.input
    override fun getOutputStream() = stream.output
    override fun isConnected() = !isClosed
    override fun setTcpNoDelay(on: Boolean) = Unit
    override fun setReuseAddress(on: Boolean) = Unit
    override fun close() {
        try {
            stream.close()
        } finally {
            super.close()
        }
    }
}

class OrcaSocketClosedException(val code: Int, val reason: String) :
    IOException(if (reason.isBlank()) "WebSocket closed ($code)" else "WebSocket closed ($code: $reason)") {
    val isIdleStopped: Boolean
        get() = code == 4410 || (code == 1012 && reason.contains("orcad stopping", ignoreCase = true))
}

internal class OrcaSocket(stream: SshStream, endpoint: URI) : Closeable {
    private val socket = ChannelSocket(stream)
    class Frame(val bytes: ByteArray, val binary: Boolean)
    private val inbox = ArrayBlockingQueue<Frame>(128)
    private val queuedBytes = java.util.concurrent.atomic.AtomicInteger()
    private val end = Frame(byteArrayOf(), false)
    private val heartbeat = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "orca-ping").apply { isDaemon = true }
    }
    private val activity = AtomicLong(System.nanoTime())
    private val inboundBytes = AtomicLong()
    private val outboundBytes = AtomicLong()
    fun activeWithin(seconds: Long) = System.nanoTime() - activity.get() < TimeUnit.SECONDS.toNanos(seconds)
    val received get() = inboundBytes.get()
    val transmitted get() = outboundBytes.get()
    @Volatile var pongs = 0
        private set
    @Volatile private var failure: IOException? = null
    private val client = object : WebSocketClient(endpoint, Draft_6455(emptyList(), 8 * 1024 * 1024 + 64)) {
        override fun onOpen(handshake: ServerHandshake) {
            activity.set(System.nanoTime())
            var nextPing = activity.get() + TimeUnit.SECONDS.toNanos(10)
            heartbeat.scheduleAtFixedRate({
                if (System.nanoTime() - activity.get() >= TimeUnit.SECONDS.toNanos(25)) {
                    stop(IOException("Orca heartbeat timed out"))
                    this@OrcaSocket.socket.close()
                } else if (isOpen && System.nanoTime() >= nextPing) {
                    sendPing()
                    nextPing += TimeUnit.SECONDS.toNanos(10)
                }
            }, 10, 5, TimeUnit.SECONDS)
        }
        override fun onWebsocketPing(conn: WebSocket, frame: Framedata) {
            activity.set(System.nanoTime())
            super.onWebsocketPing(conn, frame)
        }
        override fun onWebsocketPong(conn: WebSocket, frame: Framedata) {
            activity.set(System.nanoTime())
            pongs++
            super.onWebsocketPong(conn, frame)
        }
        override fun onMessage(message: String) = deliver(Frame(message.toByteArray(), false))
        override fun onMessage(bytes: ByteBuffer) = deliver(Frame(ByteArray(bytes.remaining()).also { bytes.get(it) }, true))
        override fun onClose(code: Int, reason: String, remote: Boolean) =
            stop(OrcaSocketClosedException(code, reason))
        override fun onError(ex: Exception) = stop(IOException("WebSocket transport error", ex))

        private fun deliver(frame: Frame) {
            activity.set(System.nanoTime())
            inboundBytes.addAndGet(frame.bytes.size.toLong())
            if (queuedBytes.addAndGet(frame.bytes.size) > 12 * 1024 * 1024 || !inbox.offer(frame)) {
                stop(IOException("Orca receive limit exceeded"))
                this@OrcaSocket.socket.close()
            }
        }
        private fun stop(error: IOException) {
            heartbeat.shutdownNow()
            if (failure == null) failure = error
            if (!inbox.offer(end)) {
                inbox.clear()
                inbox.offer(end)
            }
        }
    }

    @Suppress("DEPRECATION")
    fun connect() {
        client.setSocket(socket)
        client.connectionLostTimeout = 0
        client.isDaemon = true
        if (!client.connectBlocking(10, TimeUnit.SECONDS)) {
            throw failure ?: IOException("Orca WebSocket handshake timed out")
        }
    }

    fun send(text: String) {
        failure?.let { throw it }
        client.send(text)
        outboundBytes.addAndGet(text.toByteArray().size.toLong())
    }

    // The heartbeat owns liveness. A quiet PTY may not send a data frame for hours.
    fun receiveStream(): Frame = unpack(inbox.take())

    fun receive(deadline: Long): Frame {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw IOException("Orca reply timed out")
        val reply = inbox.poll(remaining, TimeUnit.NANOSECONDS) ?: throw IOException("Orca reply timed out")
        return unpack(reply)
    }

    private fun unpack(reply: Frame): Frame {
        if (reply === end) throw checkNotNull(failure)
        queuedBytes.addAndGet(-reply.bytes.size)
        return reply
    }

    override fun close() {
        heartbeat.shutdownNow()
        if (failure == null) failure = IOException("Orca socket closed")
        inbox.clear()
        inbox.offer(end)
        try {
            client.close()
        } finally {
            socket.close()
        }
    }
}

internal fun inflateOrcaFrame(data: ByteArray): OrcaSocket.Frame {
    if (data.firstOrNull()?.toInt() != 0x7a) return OrcaSocket.Frame(data, true)
    require(data.size >= 6)
    val binary = when (data[1].toInt()) {
        1 -> false
        2 -> true
        else -> error("Invalid Orca compression type")
    }
    val size = ByteBuffer.wrap(data, 2, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
    require(size in 0..(if (binary) 8 else 4) * 1024 * 1024)
    val output = Buffer()
    GzipSource(Buffer().write(data, 6, data.size - 6)).use { source ->
        while (source.read(output, size + 1L - output.size) != -1L) {
            require(output.size <= size)
        }
    }
    require(output.size == size.toLong())
    return OrcaSocket.Frame(output.readByteArray(), binary)
}
