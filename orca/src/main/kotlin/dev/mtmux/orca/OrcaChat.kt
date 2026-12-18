package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

class ChatTargetLost : IllegalStateException("Orca chat identity changed")
class ChatRefused : IllegalStateException("Orca chat request refused")

data class ChatTarget(val workspace: String, val agent: String, val session: String) {
    init {
        require(workspace.isNotBlank() && OrcaChat.agentId.matches(agent) && OrcaChat.sessionId.matches(session))
    }
}

private fun canonical(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(element.map(::canonical))
    else -> element
}

internal fun chatOperation(method: String, id: String, fields: JsonObject, fence: Long?, operation: String): JsonObject {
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
        internal val agentId = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
        internal val sessionId = Regex("[A-Za-z0-9_-]{8,128}")
        internal val readCapabilities = listOf(STRUCTURED, "agent-session.structured.registered-agents.v1",
            "agent-session.turn-item.v1", "agent-session.current-requests.v1")
        private const val REQUESTS = "agent-session.current-requests.v1"
        private const val QUEUE = "agent-session.queued-messages.v2"
        private val capabilities = readCapabilities + listOf("agent-session.accepted-send.v1", QUEUE)

        fun operationId() = "${System.currentTimeMillis()}-${UUID.randomUUID().toString().replace("-", "")}"
    }

    private class CursorExpired : IllegalStateException()
    private val id = target.session
    private val journal = ChatJournal(id, previous)
    @Volatile private var online = false
    @Volatile var supportsRequests = false
        private set
    @Volatile var supportsQueue = false
        private set
    @Volatile var supportsAttachments = false
        private set
    @Volatile var supportsRename = false
        private set
    @Volatile var supportsDelete = false
        private set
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
        supportsRequests = JsonPrimitive(REQUESTS) in caps
        supportsQueue = JsonPrimitive(QUEUE) in caps
        supportsAttachments = JsonPrimitive("agent-session.attachments.phone.v1") in caps
        supportsRename = JsonPrimitive("agent-session.rename.phone.v1") in caps
        supportsDelete = JsonPrimitive("agent-session.delete.phone.v1") in caps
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
                        val snapshot = checkNotNull(journal.current)
                        if (supportsRequests && snapshot.prompts.isNotEmpty() &&
                            (event.text("type") == "snapshot" || snapshot.prompts != old?.prompts ||
                                snapshot.requests.isEmpty() || snapshot.requests.any { prompt ->
                                    snapshot.items.any { it.id == prompt.id && it.revision != prompt.revision }
                                })) {
                            journal.reconcileRequests(client.connected(device, capabilities) { it.currentRequests(id) })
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

    fun review(origin: SessionRef): OrcaReview {
        require(origin.stableId == id && origin.workspaceId == target.workspace && origin.agent == target.agent)
        return OrcaReview(client, device, origin) { online && current() }
    }

    fun linkedTerminal(origin: SessionRef): InventoryItem? {
        if (!online || !current() || origin.stableId != id || origin.workspaceId != target.workspace ||
            origin.agent != target.agent) return null
        return ChatLink.resolve(client, device, origin)?.takeIf { current() && online }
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

    fun delivery(operation: String): Delivery = client.connected(device, capabilities) { rpc ->
        validate(rpc)
        val page = rpc.page("tail")
        deliveryEvidence(page)[operation] ?: when {
            page.getValue("items").jsonArray.any { it.jsonObject.text("itemId") == "orca:$operation" } ->
                Delivery.RECORDED
            rpc.call("agentSession.sendRecorded", buildJsonObject {
                put("sessionId", id)
                put("clientMessageId", operation)
            }).jsonObject["recorded"] == JsonPrimitive(true) -> Delivery.RECORDED
            else -> Delivery.UNKNOWN
        }
    }

    fun respond(prompt: ChatRequest, option: String? = null, text: String? = null) {
        val kind = if (prompt.approval) "Approval" else "Question"
        write("respondTo$kind", operationId(), prompt.fields(option, text), prompt)
    }

    fun send(text: String, operation: String, queue: Boolean = false, attachment: ChatAttachment? = null,
             progress: (Long) -> Unit = {}) {
        require((text.isNotBlank() || attachment != null) && text.length <= 64 * 1024)
        val stored = attachment?.let {
            if (!online || !current() || !writable || queue) throw ChatRefused()
            try {
                client.connected(device, capabilities) { rpc ->
                    if (!validate(rpc) || !supportsAttachments) throw ChatRefused()
                    it.upload(rpc, device.id, target, { online && current() }, progress)
                }
            } catch (error: Exception) {
                if (error is OrcaAuthRejectedException || error is ChatTargetLost || error is ChatRefused) throw error
                throw ChatUploadFailed()
            }
        }
        write("send", operation, buildJsonObject {
            if (queue) put("delivery", "queue-if-active")
            put("body", messageBody(text, stored))
        })
    }

    fun rename(name: String) {
        require(name.isNotBlank() && name.length <= 160 && name.none(Char::isISOControl))
        manage(name)
    }

    fun delete() = manage(null)

    private fun manage(name: String?) {
        val seen = synchronized(journal) { journal.current } ?: throw ChatRefused()
        if (!online || !writable || !current()) throw ChatTargetLost()
        client.connected(device, capabilities) { rpc ->
            if (!validate(rpc) || !(if (name == null) supportsDelete else supportsRename)) throw ChatRefused()
            val page = rpc.page("tail")
            val fresh = ChatJournal(id).apply { replace(page) }.current!!
            if (fresh.epoch != seen.epoch || fresh.fence != seen.fence || !fresh.canSend ||
                !seen.canSend || fresh.sequence != seen.sequence ||
                (page["queuedMessages"] as? JsonArray).orEmpty().isNotEmpty()) throw ChatRefused()
            if (!online || !current()) throw ChatTargetLost()
            val result = rpc.call(if (name == null) "agentSession.delete" else "agentSession.rename", buildJsonObject {
                put("sessionId", id)
                if (name != null) put("name", name)
            }).jsonObject
            if (name == null) {
                if (result.text("outcome") != "deleted") throw ChatRefused()
            } else if (result["applied"] != JsonPrimitive(true) || result.text("name") != name) throw ChatRefused()
        }
    }

    fun stop(turnId: String) {
        require(turnId.isNotBlank())
        write("cancel", operationId(), buildJsonObject { put("turnId", turnId) })
    }

    private fun write(method: String, operation: String, fields: JsonObject, prompt: ChatRequest? = null) {
        val seen = synchronized(journal) { journal.current } ?: throw ChatRefused()
        if (!online || !writable || !current()) throw ChatTargetLost()
        client.connected(device, capabilities) { rpc ->
            if (!validate(rpc)) throw ChatRefused()
            // Both fields may change on the desktop while the composer is open.
            val fresh = ChatJournal(id).apply { replace(rpc.page("tail")) }.current!!
            if (fresh.epoch != seen.epoch || fresh.fence <= 0 || fresh.fence != seen.fence) throw ChatRefused()
            if (prompt != null) {
                if (!supportsRequests || prompt !in seen.requests || prompt.id !in fresh.prompts ||
                    seen.toolFor(prompt) != fresh.toolFor(prompt) ||
                    rpc.currentRequests(id).singleOrNull { it.id == prompt.id } != prompt) throw ChatRequestExpired()
            } else if (method == "cancel") {
                if (fresh.turnId != fields.text("turnId") || fresh.turnId != seen.turnId) throw ChatRefused()
            } else if (fields.text("delivery") == "queue-if-active") {
                if (!supportsQueue || !fresh.canQueue || !seen.canQueue) throw ChatRefused()
            } else if (!fresh.canSend || !seen.canSend) throw ChatRefused()
            val fingerprintMethod = when (prompt?.approval) {
                true -> "respondTo:approval"
                false -> "respondTo:question"
                null -> method
            }
            val request = chatOperation(fingerprintMethod, id, fields, fresh.fence, operation)
            if (!online || !current()) throw ChatTargetLost()
            val reply = rpc.call("agentSession.$method", request).jsonObject
            if (reply["ok"] == JsonPrimitive(false)) {
                if (prompt != null) throw ChatRequestExpired()
                throw ChatRefused()
            }
            check(reply["ok"] == JsonPrimitive(true))
            val result = reply.getValue("value").jsonObject
            if (method == "send") {
                check(result.text("clientMessageId") == operation)
            } else if (prompt != null) {
                val resolution = result.getValue("resolution").jsonObject
                if (resolution.text("state") != "resolved" ||
                    fields["optionId"]?.let { it != resolution["selectedOptionId"] } == true ||
                    fields["answers"]?.let { it != resolution["answers"] } == true) throw ChatRequestExpired()
            } else if (result["cancelled"] != JsonPrimitive(true)) throw ChatRefused()
        }
    }
}
