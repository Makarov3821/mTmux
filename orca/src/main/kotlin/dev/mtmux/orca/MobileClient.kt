package dev.mtmux.orca

import dev.mtmux.core.SshClient
import kotlinx.serialization.json.*
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

internal fun json(text: String): JsonObject = try {
    Json.parseToJsonElement(text).jsonObject
} catch (_: IllegalArgumentException) {
    // JSON parser diagnostics can contain the entire invitation.
    error("Invalid Orca response")
}

class RpcRejectedException(val method: String, val code: String, val reason: String) :
    IllegalStateException("Orca RPC rejected: $method ($code)")

class OrcaAuthRejectedException(message: String = "Orca device authentication rejected") :
    IllegalStateException(message)

class OrcaIncompatibleVersionException(val protocolVersion: Int, val appVersion: String) :
    IllegalStateException("Incompatible Orca protocol version $protocolVersion ($appVersion)")

// Only a successful, authenticated status reply may identify a replacement
// process. Never repin a live socket or automatically replay an operation.
class OrcaRuntimeChangedException internal constructor(val runtimeId: String, val appVersion: String) :
    IllegalStateException("Orca runtime changed")

class MobileOffer private constructor(
    internal val server: String,
    internal val token: String,
    val suggestedPort: Int? = null
) {
    val serverPublicKey: String get() = server

    companion object {
        fun fromCli(stdout: String, expectedPort: Int): MobileOffer {
            val response = json(stdout)
            require(response["ok"] == JsonPrimitive(true))
            val result = response.getValue("result").jsonObject
            require(result["scope"] == JsonPrimitive("mobile"))
            val url = result.getValue("pairingUrl").jsonPrimitive.content
            val parsed = fromPairingUrl(url, requireLoopbackPort = expectedPort)
            return parsed
        }

        /**
         * Parses an official `orca://pair?code=...` mobile invitation.
         * When [requireLoopbackPort] is set, the advertised endpoint must match `ws://127.0.0.1:<port>`.
         * For user-imported offers, the advertised port is treated only as a suggestion;
         * callers always dial the user-confirmed loopback port over SSH direct-tcpip.
         */
        fun fromPairingUrl(url: String, requireLoopbackPort: Int? = null): MobileOffer {
            val trimmed = url.trim()
            val prefix = "orca://pair?code="
            require(trimmed.startsWith(prefix) && trimmed.length <= 65536) { "Invalid Orca pairing URL" }
            val offer = json(Base64.getUrlDecoder().decode(trimmed.substring(prefix.length)).decodeToString())
            require(offer["v"] == JsonPrimitive(2) && offer["scope"] == JsonPrimitive("mobile")) {
                "Unsupported Orca pairing offer version or scope"
            }
            val endpoint = (offer["endpoint"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            if (requireLoopbackPort != null) {
                require("relay" !in offer && endpoint == "ws://127.0.0.1:$requireLoopbackPort") {
                    "Orca offer endpoint does not match pinned loopback"
                }
            }
            val parsedPort = runCatching { URI(endpoint).port }.getOrNull()?.takeIf { it in 1..65535 }
            val key = offer.getValue("publicKeyB64").jsonPrimitive.content
            key.keyBytes()
            val token = offer.getValue("deviceToken").jsonPrimitive
            require(token.isString && token.content.isNotBlank())
            return MobileOffer(key, token.content, parsedPort)
        }
    }
}

class MobileDevice internal constructor(
    val server: String,
    val id: String,
    val revision: Int,
    internal val key: Ed25519PrivateKeyParameters
) {
    fun exportPrivateKey(): ByteArray = key.encoded.copyOf()

    companion object {
        fun fromStored(server: String, id: String, revision: Int, privateKeyBytes: ByteArray): MobileDevice {
            server.keyBytes()
            require(id.isNotBlank() && privateKeyBytes.size == 32) { "Invalid stored Orca device key" }
            return MobileDevice(server, id, revision, Ed25519PrivateKeyParameters(privateKeyBytes, 0))
        }
    }
}

private fun Ed25519PrivateKeyParameters.prove(purpose: String, hash: ByteArray): String {
    val signer = Ed25519Signer()
    signer.init(true, this)
    val message = "orca-device-proof/v1\u0000$purpose\u0000".toByteArray() + hash
    signer.update(message, 0, message.size)
    return signer.generateSignature().base64()
}

internal fun rpcResult(runtimeId: String, reply: JsonObject, id: String, method: String): JsonElement {
    check(reply["id"] == JsonPrimitive(id)) { "Unexpected Orca reply ID" }
    if (reply["ok"] != JsonPrimitive(true)) {
        val error = reply["error"] as? JsonObject
        val code = (error?.get("code") as? JsonPrimitive)?.contentOrNull ?: "unknown"
        val reason = (error?.get("message") as? JsonPrimitive)?.contentOrNull ?: ""
        throw RpcRejectedException(method, code, reason)
    }
    val actual = reply.getValue("_meta").jsonObject["runtimeId"]
    if (method == "status.get") {
        val status = reply.getValue("result").jsonObject
        check(actual is JsonPrimitive && actual.isString && actual.content.isNotBlank())
        check("runtimeId" !in status || status["runtimeId"] == actual)
        OrcaInventory.checkProtocol(status)
        if (actual.content != runtimeId)
            throw OrcaRuntimeChangedException(actual.content, status.getValue("appVersion").jsonPrimitive.content)
    }
    check(actual == JsonPrimitive(runtimeId)) { "Orca runtime changed" }
    return reply.getValue("result")
}

internal fun readParts(handle: JsonObject, call: (String, JsonObject) -> JsonElement): JsonObject {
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


internal fun decryptOrcaFrame(cipher: MobileEncryption, frame: OrcaSocket.Frame, onCompressed: () -> Unit = {}): OrcaSocket.Frame {
    if (!frame.binary) return OrcaSocket.Frame(cipher.open(Base64.getDecoder().decode(frame.bytes)), false)
    val bytes = cipher.open(frame.bytes, binary = true)
    if (bytes.firstOrNull()?.toInt() == 0x7a) onCompressed()
    return inflateOrcaFrame(bytes)
}

internal fun authenticate(
    socket: OrcaSocket, handshake: MobileHandshake, token: String?, device: MobileDevice?,
    extraCapabilities: List<String> = emptyList()
): MobileEncryption {
    socket.connect()
    socket.send(handshake.hello.toString())
    val ready = socket.receive(deadline())
    check(!ready.binary)
    val cipher = handshake.finish(json(ready.bytes.decodeToString(throwOnInvalidSequence = true)))
    val auth = buildJsonObject {
        put("type", "e2ee_auth")
        put("v", 2)
        put("transcriptHashB64", cipher.transcript.base64())
        if (device != null) {
            put("deviceId", device.id)
            put("deviceProofB64", device.key.prove("auth", cipher.transcript))
            putJsonArray("clientCapabilities") {
                add("transport.compressed-frames.v1")
                add("rpc.staged-reply.v1")
                extraCapabilities.forEach { add(it) }
            }
        } else put("deviceToken", checkNotNull(token))
    }
    socket.send(cipher.seal(auth.toString().toByteArray()).base64())
    val frame = decryptOrcaFrame(cipher, socket.receive(deadline()))
    check(!frame.binary)
    val reply = json(frame.bytes.decodeToString(throwOnInvalidSequence = true))
    if (reply != buildJsonObject {
            put("type", "e2ee_authenticated")
            put("v", 2)
            put("transcriptHashB64", cipher.transcript.base64())
        }) {
        val error = reply["error"] as? JsonObject
        if (reply["type"] == JsonPrimitive("e2ee_error") &&
            error?.get("code") == JsonPrimitive("device_revoked") && device != null &&
            (error["deviceId"] == null || error["deviceId"] == JsonPrimitive(device.id))) {
            throw OrcaAuthRejectedException()
        }
        // A registry outage, invalid invitation or protocol mismatch must not erase a stored key.
        throw IllegalStateException("Orca authentication could not be verified")
    }
    return cipher
}

/** Single-flight Mobile RPC for independent, pinned loopback servers. */
class MobileClient(private val ssh: SshClient, private val port: Int, private val runtimeId: String) {
    init { require(port in 1..65535 && runtimeId.isNotBlank()) }

    companion object {
        /** Manual invitation with an explicit SSH loopback port, even without a remote CLI. */
        fun inspectInvitation(ssh: SshClient, port: Int, offer: MobileOffer): Pair<String, String> {
            return ssh.openLoopback(port).use { stream ->
                OrcaSocket(stream, URI("ws://127.0.0.1:$port")).use { socket ->
                    val cipher = authenticate(socket, MobileHandshake(offer.server), offer.token, null)
                    val id = UUID.randomUUID().toString()
                    val request = buildJsonObject {
                        put("id", id)
                        put("deviceToken", offer.token)
                        put("method", "status.get")
                        putJsonObject("params") {}
                    }
                    socket.send(cipher.seal(request.toString().toByteArray()).base64())
                    val frame = decryptOrcaFrame(cipher, socket.receive(deadline()))
                    check(!frame.binary)
                    val reply = json(frame.bytes.decodeToString(throwOnInvalidSequence = true))
                    val runtime = reply.getValue("_meta").jsonObject.getValue("runtimeId").jsonPrimitive.content
                    require(runtime.isNotBlank())
                    val status = rpcResult(runtime, reply, id, "status.get").jsonObject
                    runtime to status.getValue("appVersion").jsonPrimitive.content
                }
            }
        }
    }

    fun register(offer: MobileOffer): MobileDevice {
        val key = Ed25519PrivateKeyParameters(SecureRandom())
        return session(offer.server, offer.token, null) { rpc ->
            // Verify the encrypted peer's runtime before registering any device.
            rpc.call("status.get")
            val registered = rpc.call("pairing.registerDeviceKey", buildJsonObject {
                put("devicePublicKeyB64", key.generatePublicKey().encoded.base64())
                put("deviceProofB64", key.prove("register", rpc.hash))
                put("deviceLabel", "mTmux")
            }).jsonObject
            MobileDevice(offer.server, registered.getValue("deviceId").jsonPrimitive.content,
                registered.getValue("credentialRevision").jsonPrimitive.int, key)
        }
    }

    fun <T> connected(
        device: MobileDevice,
        extraCapabilities: List<String> = emptyList(),
        operation: (Rpc) -> T
    ): T = session(device.server, null, device, extraCapabilities, operation)

    private fun <T> session(
        server: String,
        token: String?,
        device: MobileDevice?,
        extraCapabilities: List<String> = emptyList(),
        operation: (Rpc) -> T
    ): T {
        val handshake = MobileHandshake(server)
        val endpoint = URI("ws://127.0.0.1:$port")
        return ssh.openLoopback(port).use { stream ->
            OrcaSocket(stream, endpoint).use { socket ->
                val cipher = authenticate(socket, handshake, token, device, extraCapabilities)
                val rpc = Rpc(socket, cipher, token, runtimeId, device?.id)
                operation(rpc)
            }
        }
    }

    class Rpc internal constructor(
        private val socket: OrcaSocket,
        private val cipher: MobileEncryption,
        private val token: String?,
        private val runtimeId: String,
        private val deviceId: String?
    ) {
        internal val hash get() = cipher.transcript

        private var subscription: String? = null
        private val terminal = TerminalStream()
        internal val inboundBytes get() = socket.received
        internal val outboundBytes get() = socket.transmitted
        internal val pongs get() = socket.pongs
        internal var compressedFrames = 0
            private set
        private var credit: String? = null
        private val pending = ArrayDeque<JsonObject>()
        private var buffered = 0

        private fun receive(deadline: Long): JsonObject? {
            val message = decryptOrcaFrame(cipher, socket.receive(deadline)) { compressedFrames++ }
            if (message.binary) {
                check(subscription != null)
                terminal.accept(message.bytes)?.let(::enqueue)
                return null
            }
            return json(message.bytes.decodeToString(throwOnInvalidSequence = true))
                .takeUnless { it["_keepalive"] == JsonPrimitive(true) }
        }

        private fun enqueue(event: JsonObject) {
            buffered += event.toString().length
            check(buffered <= 2 * 1024 * 1024 && pending.size < 256) { "Orca stream backlog exceeded" }
            pending.addLast(event)
        }

        private fun acceptStream(reply: JsonObject) {
            val event = rpcResult(runtimeId, reply, checkNotNull(subscription), "terminal.subscribe").jsonObject
            if (event["type"] == JsonPrimitive("subscribed")) {
                terminal.bind(event.getValue("streamId").jsonPrimitive.long)
                if (event["outputAck"] == JsonPrimitive(true)) credit = event.getValue("streamToken").jsonPrimitive.content
            }
            enqueue(event)
        }

        private fun send(method: String, params: JsonObject): String {
            val id = UUID.randomUUID().toString()
            val request = buildJsonObject {
                put("id", id)
                if (token != null) put("deviceToken", token)
                put("method", method)
                put("params", params)
            }
            socket.send(cipher.seal(request.toString().toByteArray()).base64())
            return id
        }

        @Synchronized fun call(method: String, params: JsonObject = JsonObject(emptyMap())): JsonElement {
            val id = send(method, params)
            // A cold model probe can outlive the normal RPC deadline. Only the optional listing waits.
            val until = if (method == "agentSession.modelCatalog" && params["waitForListing"] == JsonPrimitive(true))
                System.nanoTime() + 30_000_000_000L else deadline()
            while (true) {
                val reply = receive(until) ?: continue
                val stream = subscription
                if (stream == null || reply["id"] != JsonPrimitive(stream)) {
                    val error = reply["error"] as? JsonObject
                    if (reply["id"] == JsonPrimitive(id) && method != "rpc.readStagedReply" &&
                        error?.get("code") == JsonPrimitive("reply_staged")) {
                        return rpcResult(runtimeId, readParts(error.getValue("data").jsonObject, ::call), id, method)
                    }
                    return rpcResult(runtimeId, reply, id, method)
                }
                acceptStream(reply)
            }
        }

        // This RPC owns a dedicated channel. Closing it unsubscribes without ending the chat.
        internal fun followChat(sessionId: String, consume: (JsonObject) -> Unit) =
            follow("agentSession.subscribe", buildJsonObject { put("sessionId", sessionId) }) { event ->
                check(event["sessionId"] == JsonPrimitive(sessionId))
                consume(event)
            }

        internal fun followStatus(consume: (JsonObject) -> Unit) =
            follow("agentSession.subscribeStatus", JsonObject(emptyMap()), consume)

        private fun follow(method: String, params: JsonObject, consume: (JsonObject) -> Unit) {
            val id = send(method, params)
            var first = true
            val until = deadline()
            while (true) {
                val frame = decryptOrcaFrame(cipher, if (first) socket.receive(until) else socket.receiveStream())
                check(!frame.binary)
                val reply = json(frame.bytes.decodeToString(throwOnInvalidSequence = true))
                if (reply["_keepalive"] == JsonPrimitive(true)) continue
                val event = rpcResult(runtimeId, reply, id, method).jsonObject
                if (first) check(event["type"] == JsonPrimitive("snapshot"))
                first = false
                consume(event)
            }
        }

        @Synchronized fun attach(handle: String, cols: Int, rows: Int, intent: String? = "user"): Terminal {
            check(subscription == null)
            require(handle.isNotBlank() && cols > 0 && rows > 0)
            val params = buildJsonObject {
                put("terminal", handle)
                putJsonObject("client") {
                    put("id", checkNotNull(deviceId))
                    put("type", "mobile")
                }
            }
            subscription = send("terminal.subscribe", buildJsonObject {
                params.forEach { (key, value) -> put(key, value) }
                if (intent != null) put("intent", intent)
                putJsonObject("viewport") { put("cols", cols); put("rows", rows) }
                putJsonObject("capabilities") {
                    put("terminalBinaryStream", 1)
                    put("outputAck", 1)
                }
            })
            return Terminal(this, params)
        }

        @Synchronized fun nextEvent(): JsonObject {
            checkNotNull(subscription)
            val until = deadline()
            while (pending.isEmpty()) receive(until)?.let(::acceptStream)
            return pending.removeFirst().also { buffered -= it.toString().length }
        }

        internal fun acknowledge(units: Int) {
            val token = credit ?: return
            call("terminal.ackOutput", buildJsonObject {
                put("streamToken", token)
                put("units", units)
            })
        }
    }

    class Terminal internal constructor(private val rpc: Rpc, private val target: JsonObject) {
        private var inputSession: String? = null
        private var sequence = 0L
        private var writable = true

        private var delivered = 0

        fun nextEvent(): JsonObject = rpc.nextEvent().also { event ->
            if (event["type"] == JsonPrimitive("data")) delivered += event.getValue("chunk").jsonPrimitive.content.length
        }

        fun acknowledge(units: Int) {
            require(units in 1..delivered)
            rpc.acknowledge(units)
            delivered -= units
        }

        /** Only on explicit user action. Independent headless hosts default to desktop geometry. */
        fun setPhoneFit(enabled: Boolean) {
            val mode = if (enabled) "auto" else "desktop"
            val result = rpc.call("terminal.setDisplayMode", buildJsonObject {
                target.forEach { (key, value) -> put(key, value) }
                put("mode", mode)
            }).jsonObject
            check(result["mode"] == JsonPrimitive(mode))
        }

        fun resize(cols: Int, rows: Int) {
            require(cols > 0 && rows > 0)
            val result = rpc.call("terminal.updateViewport", buildJsonObject {
                target.forEach { (key, value) -> put(key, value) }
                putJsonObject("viewport") { put("cols", cols); put("rows", rows) }
            }).jsonObject
            check(result["updated"] == JsonPrimitive(true) && result["applied"] == JsonPrimitive(true)) {
                "Orca viewport not applied"
            }
        }

        internal fun currentInputSession(): String {
            return inputSession ?: rpc.call("terminal.openInputSession", target).jsonObject
                .getValue("inputSessionId").jsonPrimitive.contentOrNull?.also { inputSession = it }
                ?: error("Orca input session unavailable")
        }

        internal fun sendSequenced(text: String, enter: Boolean, seq: Long): JsonObject {
            val session = currentInputSession()
            return rpc.call("terminal.send", buildJsonObject {
                target.forEach { (key, value) -> put(key, value) }
                put("text", text)
                put("enter", enter)
                putJsonObject("inputSequence") { put("sessionId", session); put("seq", seq) }
            }).jsonObject
        }

        @Synchronized fun send(text: String, enter: Boolean) {
            check(writable)
            writable = false
            val reply = sendSequenced(text, enter, ++sequence).getValue("send").jsonObject
            check(reply["accepted"] == JsonPrimitive(true)) { "Orca terminal input refused" }
            writable = true
        }
    }
}

private fun deadline() = System.nanoTime() + 10_000_000_000L
