package dev.mtmux.orca

import dev.mtmux.core.SshClient
import kotlinx.serialization.json.*
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.util.Base64
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class OrcaControlMode { VIEW_ONLY, TAKE_INPUT, PHONE_FIT }

enum class OrcaWriteOutcome { ACCEPTED, REFUSED, DELIVERY_UNKNOWN }

data class OrcaWriteResult(
    val outcome: OrcaWriteOutcome,
    val seq: Long = 0L,
    val bytesWritten: Int = 0
)

sealed interface OrcaTerminalEvent {
    data class Subscribed(val streamId: Long, val outputAck: Boolean) : OrcaTerminalEvent
    data class Snapshot(val serialized: String, val cols: Int?, val rows: Int?) : OrcaTerminalEvent
    data class Output(val chunk: String, val utf16Units: Int) : OrcaTerminalEvent
    data class Resized(val cols: Int, val rows: Int) : OrcaTerminalEvent
    data class Closed(val reason: String, val idleStopped: Boolean = false) : OrcaTerminalEvent
}

data class OrcaCreatedTerminal(
    val handle: String,
    val incarnationId: String?,
    val title: String,
    val worktreeId: String,
    val worktreePath: String
)

/**
 * Full-duplex live Orca Mobile terminal session over an SSH direct-tcpip channel.
 *
 * Inbound control replies (RPC) and binary terminal frames (`0x74`) are dispatched on a
 * dedicated reader thread so WebView rendering never blocks heartbeats or RPC responses.
 */
class OrcaLiveTerminal private constructor(
    private val stream: dev.mtmux.core.SshStream,
    private val socket: OrcaSocket,
    private val cipher: MobileEncryption,
    private val runtimeId: String,
    private val deviceId: String,
    val handle: String,
    val incarnationId: String?,
    private val onEvent: (OrcaTerminalEvent) -> Unit
) : Closeable {
    private val sendLock = Any()
    private val terminalStream = TerminalStream()
    private val rpcWaiters = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val closed = AtomicBoolean(false)
    private val ackLock = Any()
    private val ackScheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "orca-ack").apply { isDaemon = true }
    }
    private var ackTask: ScheduledFuture<*>? = null
    private var pendingAckUnits = 0
    @Volatile private var streamToken: String? = null
    @Volatile private var subscriptionId: String? = null
    @Volatile private var controlMode: OrcaControlMode = OrcaControlMode.VIEW_ONLY
    @Volatile private var inputSessionId: String? = null
    private val inputSequence = AtomicLong(0L)
    private val inputWriteLock = Any()
    @Volatile private var inputFrozen = false

    val currentControlMode: OrcaControlMode get() = controlMode
    val isInputFrozen: Boolean get() = inputFrozen

    private val reader = Thread({ readLoop() }, "orca-live-rx").apply {
        isDaemon = true
        start()
    }

    private fun readLoop() {
        try {
            while (!closed.get()) {
                val frame = socket.receive(System.nanoTime() + TimeUnit.SECONDS.toNanos(60))
                val message = if (frame.binary) {
                    inflateOrcaFrame(cipher.open(frame.bytes, binary = true))
                } else {
                    OrcaSocket.Frame(cipher.open(Base64.getDecoder().decode(frame.bytes)), false)
                }
                if (message.binary) {
                    terminalStream.accept(message.bytes)?.let(::dispatchStreamEvent)
                    continue
                }
                val obj = json(message.bytes.decodeToString(throwOnInvalidSequence = true))
                if (obj["_keepalive"] == JsonPrimitive(true)) continue
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull
                if (id != null && id == subscriptionId) {
                    handleSubscriptionControlMessage(obj)
                } else if (id != null) {
                    rpcWaiters.remove(id)?.complete(obj)
                }
            }
        } catch (err: Exception) {
            val idleStopped = err is OrcaSocketClosedException && err.isIdleStopped
            failAllWaiters(err)
            if (closed.compareAndSet(false, true)) {
                onEvent(OrcaTerminalEvent.Closed(err.message ?: "Orca connection closed", idleStopped))
            }
        }
    }

    private fun handleSubscriptionControlMessage(reply: JsonObject) {
        if (reply["ok"] != JsonPrimitive(true)) {
            val err = (reply["error"] as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull ?: "stream_error"
            if (closed.compareAndSet(false, true)) {
                onEvent(OrcaTerminalEvent.Closed("Orca terminal stream rejected ($err)"))
            }
            return
        }
        val res = reply["result"] as? JsonObject ?: return
        if (res["type"] == JsonPrimitive("subscribed")) {
            val streamId = res.getValue("streamId").jsonPrimitive.long
            terminalStream.bind(streamId)
            val ackEnabled = res["outputAck"] == JsonPrimitive(true)
            if (ackEnabled) {
                streamToken = (res["streamToken"] as? JsonPrimitive)?.contentOrNull
            }
            onEvent(OrcaTerminalEvent.Subscribed(streamId, ackEnabled))
        } else {
            dispatchStreamEvent(res)
        }
    }

    private fun dispatchStreamEvent(event: JsonObject) {
        when ((event["type"] as? JsonPrimitive)?.contentOrNull) {
            "scrollback" -> {
                val serialized = (event["serialized"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                val cols = (event["cols"] as? JsonPrimitive)?.intOrNull
                val rows = (event["rows"] as? JsonPrimitive)?.intOrNull
                onEvent(OrcaTerminalEvent.Snapshot(serialized, cols, rows))
            }
            "data" -> {
                val chunk = (event["chunk"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                if (chunk.isNotEmpty()) {
                    onEvent(OrcaTerminalEvent.Output(chunk, chunk.length))
                }
            }
            "resized" -> {
                val cols = (event["cols"] as? JsonPrimitive)?.intOrNull
                val rows = (event["rows"] as? JsonPrimitive)?.intOrNull
                val serialized = (event["serialized"] as? JsonPrimitive)?.contentOrNull
                if (cols != null && rows != null) {
                    onEvent(OrcaTerminalEvent.Resized(cols, rows))
                }
                if (!serialized.isNullOrEmpty()) {
                    onEvent(OrcaTerminalEvent.Snapshot(serialized, cols, rows))
                }
            }
        }
    }

    private fun sendRaw(method: String, params: JsonObject): String {
        val id = UUID.randomUUID().toString()
        val request = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
        }
        synchronized(sendLock) {
            check(!closed.get()) { "Orca terminal closed" }
            socket.send(cipher.seal(request.toString().toByteArray()).base64())
        }
        return id
    }

    fun call(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 10_000): JsonElement {
        val future = CompletableFuture<JsonObject>()
        val id = synchronized(sendLock) {
            check(!closed.get()) { "Orca terminal closed" }
            val reqId = UUID.randomUUID().toString()
            rpcWaiters[reqId] = future
            val request = buildJsonObject {
                put("id", reqId)
                put("method", method)
                put("params", params)
            }
            try {
                socket.send(cipher.seal(request.toString().toByteArray()).base64())
            } catch (err: Exception) {
                rpcWaiters.remove(reqId)
                throw err
            }
            reqId
        }
        val reply = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (err: TimeoutException) {
            rpcWaiters.remove(id)
            throw IOException("Orca RPC timed out: $method", err)
        } catch (err: ExecutionException) {
            throw (err.cause ?: err)
        }
        val error = reply["error"] as? JsonObject
        if (method != "rpc.readStagedReply" && error?.get("code") == JsonPrimitive("reply_staged")) {
            return parseResult(readStagedParts(error.getValue("data").jsonObject), id, method)
        }
        return parseResult(reply, id, method)
    }

    private fun readStagedParts(handle: JsonObject): JsonObject {
        val length = handle.getValue("length").jsonPrimitive.int
        require(length in 1..(64 * 1024 * 1024))
        val replyId = handle.getValue("replyId").jsonPrimitive.content
        val text = StringBuilder()
        var bytes = 0
        var count = 0
        while (text.length < length) {
            check(++count <= 66)
            val part = call("rpc.readStagedReply", buildJsonObject {
                put("replyId", replyId)
                put("offset", text.length)
            }).jsonObject.getValue("text").jsonPrimitive.content
            bytes += part.toByteArray().size
            require(part.isNotEmpty() && bytes <= 64 * 1024 * 1024 && text.length + part.length <= length)
            text.append(part)
        }
        return json(text.toString())
    }

    private fun parseResult(reply: JsonObject, id: String, method: String): JsonElement {
        check(reply["id"] == JsonPrimitive(id)) { "Unexpected Orca reply ID" }
        if (reply["ok"] != JsonPrimitive(true)) {
            val error = reply["error"] as? JsonObject
            val code = (error?.get("code") as? JsonPrimitive)?.contentOrNull ?: "unknown"
            val reason = (error?.get("message") as? JsonPrimitive)?.contentOrNull ?: ""
            throw RpcRejectedException(method, code, reason)
        }
        check(reply.getValue("_meta").jsonObject["runtimeId"] == JsonPrimitive(runtimeId)) {
            "Orca runtime changed"
        }
        return reply.getValue("result")
    }

    private fun targetJson(): JsonObject = buildJsonObject {
        put("terminal", handle)
        putJsonObject("client") {
            put("id", deviceId)
            put("type", "mobile")
        }
    }

    internal fun subscribe(cols: Int, rows: Int, explicitUserIntent: Boolean = true, includeViewport: Boolean = true) {
        val params = buildJsonObject {
            targetJson().forEach { (k, v) -> put(k, v) }
            if (explicitUserIntent) put("intent", "user")
            if (includeViewport && cols > 0 && rows > 0) {
                putJsonObject("viewport") { put("cols", cols); put("rows", rows) }
            }
            putJsonObject("capabilities") {
                put("terminalBinaryStream", 1)
                put("outputAck", 1)
            }
        }
        subscriptionId = sendRaw("terminal.subscribe", params)
    }

    /** Reports UTF-16 code units parsed by xterm.js; batched to match Orca credit pacing. */
    fun acknowledgeParsed(utf16Units: Int) {
        if (utf16Units <= 0 || closed.get() || streamToken == null) return
        var flushNow = 0
        synchronized(ackLock) {
            pendingAckUnits += utf16Units
            if (pendingAckUnits >= ACK_BATCH_UNITS) {
                flushNow = pendingAckUnits
                pendingAckUnits = 0
                ackTask?.cancel(false)
                ackTask = null
            } else if (ackTask == null && !ackScheduler.isShutdown) {
                ackTask = ackScheduler.schedule({ flushAck() }, ACK_DELAY_MS, TimeUnit.MILLISECONDS)
            }
        }
        if (flushNow > 0) sendAckAsync(flushNow)
    }

    private fun flushAck() {
        val units = synchronized(ackLock) {
            ackTask = null
            pendingAckUnits.also { pendingAckUnits = 0 }
        }
        if (units > 0) sendAckAsync(units)
    }

    private fun sendAckAsync(units: Int) {
        val token = streamToken ?: return
        if (closed.get()) return
        runCatching {
            call("terminal.ackOutput", buildJsonObject {
                put("streamToken", token)
                put("units", units)
            }, timeoutMs = 5_000)
        }
    }

    fun setControlMode(mode: OrcaControlMode, phoneCols: Int, phoneRows: Int) {
        val displayMode = if (mode == OrcaControlMode.PHONE_FIT) "auto" else "desktop"
        val res = call("terminal.setDisplayMode", buildJsonObject {
            targetJson().forEach { (k, v) -> put(k, v) }
            put("mode", displayMode)
        }).jsonObject
        check(res["mode"] == JsonPrimitive(displayMode)) { "Unexpected display mode reply" }
        controlMode = mode
        if (mode == OrcaControlMode.PHONE_FIT && phoneCols > 0 && phoneRows > 0) {
            resize(phoneCols, phoneRows)
        }
        if (mode != OrcaControlMode.VIEW_ONLY) {
            inputFrozen = false
        }
    }

    fun resize(cols: Int, rows: Int): Boolean {
        if (cols <= 0 || rows <= 0 || closed.get() || controlMode != OrcaControlMode.PHONE_FIT) return false
        val res = call("terminal.updateViewport", buildJsonObject {
            targetJson().forEach { (k, v) -> put(k, v) }
            putJsonObject("viewport") { put("cols", cols); put("rows", rows) }
        }).jsonObject
        return res["applied"] == JsonPrimitive(true)
    }

    /**
     * Writes sequenced input to the Orca PTY. Never auto-resends on ambiguous transport failure;
     * freezes further writes and returns [OrcaWriteOutcome.DELIVERY_UNKNOWN] so caller keeps draft.
     */
    fun writeInput(text: String, enter: Boolean = false): OrcaWriteResult = synchronized(inputWriteLock) {
        if (closed.get() || controlMode == OrcaControlMode.VIEW_ONLY || inputFrozen) {
            return OrcaWriteResult(OrcaWriteOutcome.REFUSED)
        }
        val session = try {
            inputSessionId ?: call("terminal.openInputSession", targetJson()).jsonObject
                .getValue("inputSessionId").jsonPrimitive.contentOrNull
                ?.also { inputSessionId = it }
                ?: return OrcaWriteResult(OrcaWriteOutcome.REFUSED)
        } catch (_: Exception) {
            inputFrozen = true
            return OrcaWriteResult(OrcaWriteOutcome.REFUSED)
        }
        val seq = inputSequence.incrementAndGet()
        return try {
            val reply = call("terminal.send", buildJsonObject {
                targetJson().forEach { (k, v) -> put(k, v) }
                put("text", text)
                put("enter", enter)
                putJsonObject("inputSequence") {
                    put("sessionId", session)
                    put("seq", seq)
                }
            }).jsonObject.getValue("send").jsonObject
            val accepted = reply["accepted"] == JsonPrimitive(true)
            val written = (reply["bytesWritten"] as? JsonPrimitive)?.intOrNull ?: 0
            if (accepted) {
                OrcaWriteResult(OrcaWriteOutcome.ACCEPTED, seq, written)
            } else {
                inputFrozen = true
                OrcaWriteResult(OrcaWriteOutcome.REFUSED, seq, written)
            }
        } catch (_: RpcRejectedException) {
            inputFrozen = true
            OrcaWriteResult(OrcaWriteOutcome.REFUSED, seq)
        } catch (_: Exception) {
            inputFrozen = true
            OrcaWriteResult(OrcaWriteOutcome.DELIVERY_UNKNOWN, seq)
        }
    }

    /** Cleanly releases phone fit back to desktop geometry and detaches without stopping remote PTY. */
    fun detach() {
        if (controlMode == OrcaControlMode.PHONE_FIT && !closed.get()) {
            runCatching {
                call("terminal.setDisplayMode", buildJsonObject {
                    targetJson().forEach { (k, v) -> put(k, v) }
                    put("mode", "desktop")
                }, timeoutMs = 2_000)
            }
        }
        close()
    }

    override fun close() {
        val wasOpen = closed.compareAndSet(false, true)
        ackScheduler.shutdownNow()
        failAllWaiters(IOException("Orca terminal closed"))
        runCatching { socket.close() }
        runCatching { stream.close() }
        if (wasOpen) {
            onEvent(OrcaTerminalEvent.Closed("Detached"))
        }
    }

    private fun failAllWaiters(err: Throwable) {
        val iter = rpcWaiters.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            iter.remove()
            entry.value.completeExceptionally(err)
        }
    }

    companion object {
        private const val ACK_BATCH_UNITS = 64 * 1024
        private const val ACK_DELAY_MS = 250L

        /**
         * Connects over SSH direct-tcpip, authenticates with [device], verifies the existing
         * terminal [handle] (and optional [expectedIncarnationId]) still exists on this local server,
         * and starts streaming without ever implicitly creating a new terminal.
         */
        fun attachExisting(
            ssh: SshClient,
            port: Int,
            runtimeId: String,
            device: MobileDevice,
            handle: String,
            expectedIncarnationId: String?,
            cols: Int,
            rows: Int,
            initialMode: OrcaControlMode = OrcaControlMode.PHONE_FIT,
            onEvent: (OrcaTerminalEvent) -> Unit
        ): OrcaLiveTerminal {
            require(port in 1..65535 && runtimeId.isNotBlank() && handle.isNotBlank())
            val handshake = MobileHandshake(device.server)
            val stream = ssh.openLoopback(port)
            val socket = OrcaSocket(stream, URI("ws://127.0.0.1:$port"))
            try {
                socket.connect()
                socket.send(handshake.hello.toString())
                val ready = socket.receive(System.nanoTime() + 10_000_000_000L)
                check(!ready.binary)
                val cipher = handshake.finish(json(ready.bytes.decodeToString(throwOnInvalidSequence = true)))
                val authReq = buildJsonObject {
                    put("type", "e2ee_auth")
                    put("v", 2)
                    put("transcriptHashB64", cipher.transcript.base64())
                    put("deviceId", device.id)
                    put("deviceProofB64", proveDevice(device, "auth", cipher.transcript))
                    putJsonArray("clientCapabilities") {
                        add("transport.compressed-frames.v1")
                        add("rpc.staged-reply.v1")
                        add("terminal.host-pane-respawn.v1")
                    }
                }
                socket.send(cipher.seal(authReq.toString().toByteArray()).base64())
                val authRaw = socket.receive(System.nanoTime() + 10_000_000_000L)
                val authMsg = if (authRaw.binary) {
                    inflateOrcaFrame(cipher.open(authRaw.bytes, binary = true))
                } else {
                    OrcaSocket.Frame(cipher.open(Base64.getDecoder().decode(authRaw.bytes)), false)
                }
                val authReply = json(authMsg.bytes.decodeToString(throwOnInvalidSequence = true))
                if (authReply != buildJsonObject {
                        put("type", "e2ee_authenticated")
                        put("v", 2)
                        put("transcriptHashB64", cipher.transcript.base64())
                    }) {
                    throw OrcaAuthRejectedException()
                }

                val live = OrcaLiveTerminal(stream, socket, cipher, runtimeId, device.id, handle, expectedIncarnationId, onEvent)
                try {
                    // Verify protocol compatibility and exact target terminal existence before subscribing.
                    val status = live.call("status.get").jsonObject
                    val proto = (status["protocolVersion"] as? JsonPrimitive)?.intOrNull ?: 0
                    val ver = (status["appVersion"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    if (proto !in OrcaInventory.MIN_PROTOCOL_VERSION..OrcaInventory.MAX_PROTOCOL_VERSION) {
                        throw OrcaIncompatibleVersionException(proto, ver)
                    }
                    val list = live.call("terminal.list").jsonObject.getValue("terminals").jsonArray
                    val matched = list.firstOrNull { (it as? JsonObject)?.get("handle") == JsonPrimitive(handle) }?.jsonObject
                        ?: throw IllegalStateException("Orca terminal no longer exists")
                    val execHost = (matched["executionHostId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    check(OrcaInventory.isLocalExecutionHost(execHost, runtimeId)) {
                        "Orca terminal does not belong to this local server"
                    }
                    val actualInc = (matched["incarnationId"] as? JsonPrimitive)?.contentOrNull
                    if (!expectedIncarnationId.isNullOrBlank() && actualInc != null && actualInc != expectedIncarnationId) {
                        throw IllegalStateException("Orca terminal incarnation changed")
                    }
                    val initialDisplayMode = if (initialMode == OrcaControlMode.PHONE_FIT) "auto" else "desktop"
                    live.call("terminal.setDisplayMode", buildJsonObject {
                        live.targetJson().forEach { (k, v) -> put(k, v) }
                        put("mode", initialDisplayMode)
                    })
                    live.controlMode = initialMode
                    live.subscribe(
                        cols = cols,
                        rows = rows,
                        explicitUserIntent = initialMode == OrcaControlMode.PHONE_FIT,
                        includeViewport = initialMode == OrcaControlMode.PHONE_FIT
                    )
                    return live
                } catch (err: Exception) {
                    live.close()
                    throw err
                }
            } catch (err: Exception) {
                runCatching { socket.close() }
                runCatching { stream.close() }
                throw err
            }
        }

        /** Creates a new ordinary terminal inside an existing local workspace on this Orca Server. */
        fun createTerminal(
            ssh: SshClient,
            port: Int,
            runtimeId: String,
            device: MobileDevice,
            worktreeId: String,
            worktreePath: String,
            title: String
        ): OrcaCreatedTerminal {
            require(worktreeId.isNotBlank() && title.isNotBlank())
            return MobileClient(ssh, port, runtimeId).connected(device) { rpc ->
                val created = rpc.call("session.tabs.createTerminal", buildJsonObject {
                    put("worktree", worktreeId)
                    put("title", title.trim())
                }).jsonObject
                val termObj = (created["terminal"] as? JsonObject) ?: created
                val handle = (termObj["handle"] as? JsonPrimitive)?.contentOrNull
                    ?: ((created["tab"] as? JsonObject)?.get("terminal") as? JsonPrimitive)?.contentOrNull
                    ?: error("Orca createTerminal did not return a terminal handle")
                val incarnation = (termObj["incarnationId"] as? JsonPrimitive)?.contentOrNull
                OrcaCreatedTerminal(handle, incarnation, title.trim(), worktreeId, worktreePath)
            }
        }

        private fun proveDevice(device: MobileDevice, purpose: String, hash: ByteArray): String {
            val signer = org.bouncycastle.crypto.signers.Ed25519Signer()
            signer.init(true, device.key)
            val message = "orca-device-proof/v1\u0000$purpose\u0000".toByteArray() + hash
            signer.update(message, 0, message.size)
            return signer.generateSignature().base64()
        }
    }
}
