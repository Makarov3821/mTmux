package dev.mtmux.orca

import dev.mtmux.core.SshClient
import kotlinx.serialization.json.*
import java.io.Closeable
import java.io.IOException
import java.net.URI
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
    data class Closed(val reason: String, val idleStopped: Boolean = false, val retryable: Boolean = false) : OrcaTerminalEvent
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
    initialIncarnationId: String?,
    private val onEvent: (OrcaTerminalEvent) -> Unit
) : Closeable {
    var incarnationId: String? = initialIncarnationId
        private set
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

    @Volatile var writable = false
        private set
    @Volatile var worktreeId: String? = null
        private set
    @Volatile var worktreePath: String? = null
        private set
    private val firstSnapshot = CompletableFuture<Unit>()
    private val modeLock = Any()
    val currentControlMode: OrcaControlMode get() = controlMode
    val isInputFrozen: Boolean get() = inputFrozen

    private val reader = Thread({ readLoop() }, "orca-live-rx").apply {
        isDaemon = true
        start()
    }

    private fun readLoop() {
        try {
            while (!closed.get()) {
                val message = decryptOrcaFrame(cipher, socket.receiveStream())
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
            terminate(err)
        }
    }

    private fun terminate(err: Exception) {
        if (!closed.compareAndSet(false, true)) return
        val idle = (err as? OrcaSocketClosedException)?.isIdleStopped == true ||
            (err as? RpcRejectedException)?.code == "runtime_idle_stopped"
        val retry = !idle && err is IOException &&
            (err !is OrcaSocketClosedException || err.code in setOf(1001, 1006, 1011, 1012, 1013))
        firstSnapshot.completeExceptionally(err)
        failAllWaiters(err)
        try {
            onEvent(OrcaTerminalEvent.Closed("Orca stream closed", idle, retry))
        } finally {
            release()
        }
    }

    private fun handleSubscriptionControlMessage(reply: JsonObject) {
        rpcResult(runtimeId, reply, checkNotNull(subscriptionId), "terminal.subscribe")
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
                firstSnapshot.complete(Unit)
            }
            "closed", "exit", "exited", "unsubscribed" -> error("Terminal exited")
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

    private fun sendRaw(method: String, params: JsonObject, id: String) {
        val request = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
        }
        synchronized(sendLock) {
            check(!closed.get()) { "Orca terminal closed" }
            socket.send(cipher.seal(request.toString().toByteArray()).base64())
        }
    }

    fun call(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 10_000): JsonElement {
        val future = CompletableFuture<JsonObject>()
        val id = UUID.randomUUID().toString()
        rpcWaiters[id] = future
        val reply = try {
            sendRaw(method, params, id)
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (err: TimeoutException) {
            throw IOException("Orca RPC timed out: $method", err)
        } catch (err: ExecutionException) {
            throw (err.cause ?: err)
        } finally {
            rpcWaiters.remove(id)
        }
        val error = reply["error"] as? JsonObject
        if (method != "rpc.readStagedReply" && error?.get("code") == JsonPrimitive("reply_staged")) {
            val staged = readParts(error.getValue("data").jsonObject) { name, body -> call(name, body) }
            return rpcResult(runtimeId, staged, id, method)
        }
        return rpcResult(runtimeId, reply, id, method)
    }

    /** Check a stale connection after the Android default network changes. */
    fun checkConnection() {
        if (closed.get() || socket.activeWithin(3)) return
        try {
            call("status.get", timeoutMs = 8_000)
        } catch (err: Exception) {
            terminate(err)
        }
    }

    fun resolvePath(path: String): String? {
        val workspace = worktreeId ?: return null
        val result = call("files.resolveTerminalPath", buildJsonObject {
            put("worktree", workspace)
            put("terminal", handle)
            put("pathText", path)
        }).jsonObject
        if (result["exists"] != JsonPrimitive(true) || result["isDirectory"] == JsonPrimitive(true)) return null
        return result["absolutePath"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith('/') }
            ?: result["relativePath"]?.jsonPrimitive?.contentOrNull?.let { relative ->
                worktreePath?.let { "${it.trimEnd('/')}/$relative" }
            }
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
        val id = UUID.randomUUID().toString()
        subscriptionId = id
        sendRaw("terminal.subscribe", params, id)
        try {
            firstSnapshot.get(15, TimeUnit.SECONDS)
        } catch (err: ExecutionException) {
            throw err.cause ?: err
        } catch (err: TimeoutException) {
            throw IOException("Orca initial snapshot timed out", err)
        }
    }

    /** Reports UTF-16 code units parsed by xterm.js; batched to match Orca credit pacing. */
    fun acknowledgeParsed(utf16Units: Int) {
        if (utf16Units <= 0 || closed.get() || streamToken == null) return
        synchronized(ackLock) {
            if (closed.get()) return
            pendingAckUnits += utf16Units
            val immediate = pendingAckUnits >= ACK_BATCH_UNITS
            if (ackTask != null && (!immediate || ackTask!!.getDelay(TimeUnit.MILLISECONDS) <= 0)) return
            ackTask?.cancel(false)
            ackTask = ackScheduler.schedule(::flushAck, if (immediate) 0L else ACK_DELAY_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun flushAck() {
        val units = synchronized(ackLock) {
            ackTask = null
            pendingAckUnits.also { pendingAckUnits = 0 }
        }
        if (units <= 0 || closed.get()) return
        try {
            val result = call("terminal.ackOutput", buildJsonObject {
                put("streamToken", checkNotNull(streamToken))
                put("units", units)
            }, timeoutMs = 5_000)
            if (result.jsonObject["credited"] != JsonPrimitive(true)) throw IOException("Output credit lost")
        } catch (err: Exception) {
            // Credits are incremental. An ambiguous reply requires a fresh snapshot, never a replay.
            terminate(err)
        }
    }

    private fun display(mode: String) {
        val result = call("terminal.setDisplayMode", buildJsonObject {
            targetJson().forEach { (k, v) -> put(k, v) }
            put("mode", mode)
        }, timeoutMs = 3_000).jsonObject
        check(result["mode"] == JsonPrimitive(mode))
    }

    private var ownsFit = false

    fun setControlMode(mode: OrcaControlMode, phoneCols: Int, phoneRows: Int) = synchronized(modeLock) {
        check(!closed.get())
        if (mode != OrcaControlMode.VIEW_ONLY) {
            check(writable && !inputFrozen)
            synchronized(inputWriteLock) { openInputSession() }
        }
        if (mode == OrcaControlMode.PHONE_FIT) {
            require(phoneCols > 0 && phoneRows > 0)
            try {
                display("auto")
                ownsFit = true
                check(updateViewport(phoneCols, phoneRows)) { "Orca viewport not applied" }
            } catch (err: Exception) {
                if (ownsFit) runCatching { display("desktop"); ownsFit = false }
                throw err
            }
        } else if (ownsFit) {
            display("desktop")
            ownsFit = false
        }
        controlMode = mode
    }

    fun resize(cols: Int, rows: Int): Boolean = synchronized(modeLock) {
        if (cols <= 0 || rows <= 0 || closed.get() || controlMode != OrcaControlMode.PHONE_FIT) return false
        updateViewport(cols, rows)
    }

    private fun updateViewport(cols: Int, rows: Int): Boolean {
        val res = call("terminal.updateViewport", buildJsonObject {
            targetJson().forEach { (k, v) -> put(k, v) }
            putJsonObject("viewport") { put("cols", cols); put("rows", rows) }
        }).jsonObject
        return res["updated"] == JsonPrimitive(true) && res["applied"] == JsonPrimitive(true)
    }

    private fun openInputSession(): String = inputSessionId ?: checkNotNull(
        call("terminal.openInputSession", targetJson()).jsonObject["inputSessionId"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
    ).also { inputSessionId = it }

    /**
     * Writes sequenced input to the Orca PTY. Never auto-resends on ambiguous transport failure;
     * freezes further writes and returns [OrcaWriteOutcome.DELIVERY_UNKNOWN] so caller keeps draft.
     */
    fun writeInput(text: String, enter: Boolean = false): OrcaWriteResult = synchronized(inputWriteLock) {
        if (closed.get() || controlMode == OrcaControlMode.VIEW_ONLY || inputFrozen) {
            return OrcaWriteResult(OrcaWriteOutcome.REFUSED)
        }
        val session = inputSessionId ?: return OrcaWriteResult(OrcaWriteOutcome.REFUSED)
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
            if (reply["writeSettlement"]?.jsonObject?.get("outcome") == JsonPrimitive("unverifiable")) {
                inputFrozen = true
                OrcaWriteResult(OrcaWriteOutcome.DELIVERY_UNKNOWN, seq)
            } else if (accepted) {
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
        synchronized(modeLock) {
            if (ownsFit && !closed.get()) runCatching { display("desktop") }
            close()
        }
    }

    private fun release() {
        synchronized(ackLock) { ackScheduler.shutdownNow() }
        runCatching { socket.close() }
        runCatching { stream.close() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val error = IOException("Orca terminal closed")
        firstSnapshot.completeExceptionally(error)
        failAllWaiters(error)
        release()
        onEvent(OrcaTerminalEvent.Closed("Detached"))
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
            initialMode: OrcaControlMode = OrcaControlMode.VIEW_ONLY,
            onEvent: (OrcaTerminalEvent) -> Unit
        ): OrcaLiveTerminal {
            require(port in 1..65535 && runtimeId.isNotBlank() && handle.isNotBlank())
            val handshake = MobileHandshake(device.server)
            val stream = ssh.openLoopback(port)
            val socket = OrcaSocket(stream, URI("ws://127.0.0.1:$port"))
            try {
                val cipher = authenticate(socket, handshake, null, device)
                val live = OrcaLiveTerminal(stream, socket, cipher, runtimeId, device.id, handle, expectedIncarnationId, onEvent)
                try {
                    // Verify protocol compatibility and exact target terminal existence before subscribing.
                    val status = live.call("status.get").jsonObject
                    OrcaInventory.checkProtocol(status)
                    check(JsonPrimitive("terminal.binary-stream.v1") in status.getValue("capabilities").jsonArray)
                    val list = live.call("terminal.list", buildJsonObject {
                        putJsonArray("handles") { add(handle) }
                        put("includePreview", false)
                        put("includeVisualLayouts", false)
                        put("requireFreshPtyLiveness", true)
                    }).jsonObject.getValue("terminals").jsonArray
                    val matched = list.firstOrNull { (it as? JsonObject)?.get("handle") == JsonPrimitive(handle) }?.jsonObject
                        ?: throw IllegalStateException("Orca terminal no longer exists")
                    val execHost = (matched["executionHostId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    check(OrcaInventory.isLocalExecutionHost(execHost, runtimeId)) {
                        "Orca terminal does not belong to this local server"
                    }
                    val actualInc = (matched["incarnationId"] as? JsonPrimitive)?.contentOrNull
                    if (!expectedIncarnationId.isNullOrBlank() && actualInc != expectedIncarnationId) {
                        throw IllegalStateException("Orca terminal incarnation changed")
                    }
                    check(matched["orphaned"] != JsonPrimitive(true) && matched["connected"] != JsonPrimitive(false))
                    live.incarnationId = actualInc
                    live.writable = matched["writable"] == JsonPrimitive(true) &&
                        OrcaInventory.supportsOrderedInput(status)
                    live.worktreeId = matched["worktreeId"]?.jsonPrimitive?.contentOrNull
                    live.worktreePath = matched["worktreePath"]?.jsonPrimitive?.contentOrNull
                    live.subscribe(cols, rows, explicitUserIntent = false, includeViewport = false)
                    if (initialMode != OrcaControlMode.VIEW_ONLY) live.setControlMode(initialMode, cols, rows)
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
                val status = rpc.call("status.get").jsonObject
                OrcaInventory.checkProtocol(status)
                check(JsonPrimitive("session-tabs.create-terminal-shell.v1") in status.getValue("capabilities").jsonArray)
                val worktrees = OrcaInventory.listAll("worktrees") { limit ->
                    rpc.call("worktree.list", buildJsonObject { put("limit", limit) }).jsonObject
                }.getValue("worktrees").jsonArray
                val target = worktrees.single { it.jsonObject["id"] == JsonPrimitive(worktreeId) }.jsonObject
                check(target["path"] == JsonPrimitive(worktreePath))
                val host = target["executionHostId"] ?: target["hostId"]
                check(OrcaInventory.isLocalExecutionHost(host?.jsonPrimitive?.contentOrNull.orEmpty(), runtimeId))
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

    }
}
