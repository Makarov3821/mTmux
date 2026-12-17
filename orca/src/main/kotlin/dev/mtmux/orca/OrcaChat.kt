package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

class ChatTargetLost : IllegalStateException("Orca chat identity changed")
class ChatRefused : IllegalStateException("Orca chat request refused")

data class ChatTarget(val workspace: String, val agent: String, val session: String) {
    init {
        require(workspace.isNotBlank() && agent in OrcaChat.agents && OrcaChat.sessionId.matches(session))
    }
}

private fun canonical(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(element.map(::canonical))
    else -> element
}

internal fun chatOperation(method: String, id: String, fields: JsonObject, fence: Long, operation: String): JsonObject {
    val input = buildJsonObject {
        put("method", "agentSession.$method")
        put("sessionId", id)
        put("fields", fields)
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical(input).toString().encodeToByteArray())
    return buildJsonObject {
        putJsonObject("envelope") {
            put("sessionId", id)
            put("expectedRuntimeFence", fence)
            put("clientOperationId", operation)
            put("payloadFingerprint", digest.joinToString("") { "%02x".format(it) })
        }
        fields.forEach { (key, value) -> put(key, value) }
    }
}

/**
 * A single existing chat. The caller owns the SSH connection and closes it to end watch().
 * Streaming and short-lived control calls use independent channels on the same verified SSH transport.
 */
class OrcaChat(
    private val client: MobileClient,
    private val device: MobileDevice,
    private val target: ChatTarget,
    previous: ChatHistory? = null,
    private val current: () -> Boolean = { true }
) {
    companion object {
        internal const val STRUCTURED = "agent-session.structured.v1"
        internal val agents = setOf("codex", "opencode")
        internal val sessionId = Regex("[A-Za-z0-9_-]{8,128}")
        internal val readCapabilities = listOf(STRUCTURED, "agent-session.structured.registered-agents.v1",
            "agent-session.turn-item.v1", "agent-session.current-requests.v1")
        private val capabilities = readCapabilities + "agent-session.accepted-send.v1"

        fun operationId() = "${System.currentTimeMillis()}-${UUID.randomUUID().toString().replace("-", "")}"
    }

    private class CursorExpired : IllegalStateException()
    private val id = target.session
    private val journal = ChatJournal(id, previous)
    @Volatile private var online = false
    @Volatile var writable = false
        private set
    @Volatile private var publish: ((ChatHistory) -> Unit)? = null

    private fun validate(rpc: MobileClient.Rpc): Boolean {
        if (!current()) throw ChatTargetLost()
        val status = rpc.call("status.get").jsonObject
        OrcaInventory.checkProtocol(status)
        val caps = status.getValue("capabilities").jsonArray
        if (JsonPrimitive(STRUCTURED) !in caps) throw ChatTargetLost()
        val listing = rpc.call("session.tabs.listAll").jsonObject
        if (listing["truncated"] == JsonPrimitive(true)) throw ChatTargetLost()
        val frames = listing.getValue("snapshots").jsonArray
        val (workspace, tab) = frames.flatMap { frame ->
            val snapshot = frame.jsonObject
            (snapshot["tabs"] as? JsonArray).orEmpty().mapNotNull {
                val item = it.jsonObject
                if (item.text("type") == "agent-session" && item.text("sessionId") == id)
                    snapshot.text("worktree") to item else null
            }
        }.singleOrNull() ?: throw ChatTargetLost()
        if (workspace != target.workspace || tab.text("agent") != target.agent || !current()) throw ChatTargetLost()
        return status.text("appVersion") in OrcaInventory.VERIFIED_VERSIONS &&
            JsonPrimitive("agent-session.send-recorded.v1") in caps &&
            tab["writable"] != JsonPrimitive(false)
    }

    private fun MobileClient.Rpc.page(direction: String, cursor: JsonObject? = null): JsonObject {
        val reply = call("agentSession.history", buildJsonObject {
            put("sessionId", id)
            put("direction", direction)
            put("limit", 80)
            if (cursor != null) put("cursor", cursor)
        }).jsonObject
        if (reply["ok"] != JsonPrimitive(true)) {
            if (direction == "after") throw CursorExpired()
            throw ChatTargetLost()
        }
        return reply.getValue("page").jsonObject.also {
            if (it.text("sessionId") != id) throw ChatTargetLost()
        }
    }

    // A coalesced batch may advance more than one journal sequence. Use the authoritative
    // after page to bridge the jump, and explicitly mark a reset if continuity cannot be proved.
    private fun recover(previous: ChatHistory) {
        client.connected(device, capabilities) { rpc ->
            val page = try {
                rpc.page("after", previous.cursor())
            } catch (_: CursorExpired) {
                null
            } catch (error: RpcRejectedException) {
                if (error.code == "agent_session_identity_required") throw ChatTargetLost()
                null
            }
            if (page == null || !journal.after(page)) journal.replace(rpc.page("tail"), gap = true)
        }
    }

    fun watch(onHistory: (ChatHistory) -> Unit) {
        publish = onHistory
        try {
            client.connected(device, capabilities) { rpc ->
                writable = validate(rpc)
                rpc.followChat(id) { event ->
                    if (!current()) throw ChatTargetLost()
                    synchronized(journal) {
                        val old = journal.current
                        when (event.text("type")) {
                            "snapshot" -> {
                                val page = event.getValue("page").jsonObject
                                when {
                                    old == null -> journal.replace(page)
                                    page.text("epoch") != old.epoch -> journal.replace(page, gap = true)
                                    else -> recover(old)
                                }
                            }
                            "batch" -> {
                                checkNotNull(old)
                                val cursor = event.getValue("batch").jsonObject.getValue("cursor").jsonObject
                                if (cursor.text("epoch") != old.epoch ||
                                    cursor.getValue("sequence").jsonPrimitive.long > old.sequence + 1) recover(old)
                                // An authoritative recovery can overtake a queued batch from an old epoch.
                                if (cursor.text("epoch") == journal.current?.epoch) journal.batch(event)
                            }
                            else -> {
                                // Unknown stream control messages may invalidate our cursor.
                                checkNotNull(old)
                                recover(old)
                            }
                        }
                        if (!current()) throw ChatTargetLost()
                        online = true
                        onHistory(checkNotNull(journal.current))
                    }
                }
            }
        } finally {
            online = false
            publish = null
        }
    }

    fun loadOlder() {
        val before = synchronized(journal) { journal.current?.before } ?: return
        if (!online || !current()) throw ChatTargetLost()
        val page = client.connected(device, capabilities) { it.page("before", before) }
        synchronized(journal) {
            if (!online || !current()) throw ChatTargetLost()
            journal.older(page, before)
            publish?.invoke(checkNotNull(journal.current))
        }
    }

    fun recorded(operation: String): Boolean = client.connected(device, capabilities) { rpc ->
        validate(rpc)
        rpc.call("agentSession.sendRecorded", buildJsonObject {
            put("sessionId", id)
            put("clientMessageId", operation)
        }).jsonObject["recorded"] == JsonPrimitive(true)
    }

    fun send(text: String, operation: String) {
        require(text.isNotBlank() && text.length <= 64 * 1024)
        write("send", operation, buildJsonObject {
            putJsonObject("body") {
                put("kind", "message")
                put("role", "user")
                putJsonArray("blocks") {
                    addJsonObject { put("type", "text"); put("text", text) }
                }
            }
        })
    }

    fun stop(turnId: String) {
        require(turnId.isNotBlank())
        write("cancel", operationId(), buildJsonObject { put("turnId", turnId) })
    }

    private fun write(method: String, operation: String, fields: JsonObject) {
        val seen = synchronized(journal) { journal.current } ?: throw ChatRefused()
        if (!online || !writable || !current()) throw ChatTargetLost()
        client.connected(device, capabilities) { rpc ->
            if (!validate(rpc)) throw ChatRefused()
            // Both fields may change on the desktop while the composer is open.
            val fresh = ChatJournal(id).apply { replace(rpc.page("tail")) }.current!!
            if (fresh.epoch != seen.epoch || fresh.fence <= 0 || fresh.fence != seen.fence) throw ChatRefused()
            if (method == "cancel") {
                if (fresh.turnId != fields.text("turnId") || fresh.turnId != seen.turnId) throw ChatRefused()
            } else if (fresh.working || fresh.prompts.isNotEmpty()) throw ChatRefused()
            val request = chatOperation(method, id, fields, fresh.fence, operation)
            if (!online || !current()) throw ChatTargetLost()
            val reply = rpc.call("agentSession.$method", request).jsonObject
            if (reply["ok"] == JsonPrimitive(false)) throw ChatRefused()
            check(reply["ok"] == JsonPrimitive(true))
            val result = reply.getValue("value").jsonObject
            if (method == "send") {
                check(result.text("clientMessageId") == operation)
            } else if (result["cancelled"] != JsonPrimitive(true)) throw ChatRefused()
        }
    }
}
