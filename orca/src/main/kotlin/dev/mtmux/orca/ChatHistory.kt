package dev.mtmux.orca

import dev.mtmux.core.AgentState
import kotlinx.serialization.json.*

internal fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
internal fun chatOutcome(value: String?) = when (value) {
    "failed", "failure", "error" -> AgentState.FAILED
    "cancellation", "cancelled", "canceled", "stopped", "interrupted", "aborted" -> AgentState.STOPPED
    "success", "completed", "done", null -> AgentState.COMPLETED
    else -> AgentState.UNKNOWN
}

enum class ChatRole { USER, ASSISTANT, QUESTION, APPROVAL, TOOL, NOTICE }

data class ChatItem(
    val id: String, val revision: Long, val sequence: Long, val role: ChatRole, val content: String,
    val request: ChatRequest? = null, val tool: ChatTool? = null, val turn: String? = null,
    val attachments: List<String> = emptyList()
)

internal fun chatItem(item: JsonObject): ChatItem? {
    val body = item.getValue("body").jsonObject
    val attachments = mutableListOf<String>()
    val (role, content) = when (body.text("kind")) {
        "message" -> {
            val role = if (body.text("role") == "user") ChatRole.USER else ChatRole.ASSISTANT
            role to body.getValue("blocks").jsonArray.mapNotNull { block ->
                val part = block.jsonObject
                if (role == ChatRole.USER && part.text("type") == "image-ref") {
                    val file = part.text("path")?.replace('\\', '/')?.substringAfterLast('/')
                    attachments += file ?: part.text("alt").orEmpty()
                }
                part.takeIf { it.text("type") == "text" }?.text("text")?.let { text ->
                    if (role == ChatRole.USER) documentText(text, attachments) else text
                }
            }.joinToString("\n")
        }
        "approval" -> ChatRole.APPROVAL to body.text("title").orEmpty()
        "question" -> ChatRole.QUESTION to body.text("question").orEmpty()
        "tool-call" -> ChatRole.TOOL to body.text("name").orEmpty()
        "status" -> ChatRole.NOTICE to body.text("text").orEmpty()
        else -> return null // Turns and provider metadata are not transcript text.
    }
    return ChatItem(item.getValue("itemId").jsonPrimitive.content, item.number("revision"),
        item.number("sequence"), role, content, request(item),
        if (role == ChatRole.TOOL) body.tool() else null, item.turnKey(), attachments)
}

/** Retain display fields only. Never store provider payloads, tool inputs or full transcripts on disk. */
@ConsistentCopyVisibility
data class ChatHistory internal constructor(
    val items: List<ChatItem>,
    val state: AgentState,
    val hasOlder: Boolean,
    val syncedAt: Long,
    val gap: Boolean,
    val turnId: String?,
    internal val epoch: String,
    internal val sequence: Long,
    internal val before: JsonObject?,
    internal val fence: Long,
    internal val removed: Set<String>,
    internal val working: Boolean,
    internal val prompts: List<String>,
    internal val turn: JsonObject?,
    val requests: List<ChatRequest> = emptyList(),
    val deliveries: Map<String, Delivery> = emptyMap()
) {
    val canQueue: Boolean get() = working && prompts.isEmpty() && requests.isEmpty() && fence > 0
    fun toolFor(prompt: ChatRequest): ChatTool? {
        if (!prompt.approval || prompt.turn == null) return null
        return items.filter { it.turn == prompt.turn }.mapNotNull { it.tool }.singleOrNull {
            it.command != null && (it.command == prompt.detail || it.command == prompt.title)
        }
    }

    val canSend: Boolean get() = !working && requests.isEmpty() && prompts.isEmpty() && fence > 0
    internal fun cursor() = buildJsonObject { put("epoch", epoch); put("sequence", sequence) }
}

/** Serialized by the stream reader and the older-page loader. Equal cursors can carry different fields. */
internal class ChatJournal(private val id: String, initial: ChatHistory? = null) {
    var current: ChatHistory? = initial
        private set

    private fun checkPage(page: JsonObject) {
        if (page.text("sessionId") != id || page.text("epoch").isNullOrBlank()) throw ChatTargetLost()
    }

    fun replace(page: JsonObject, gap: Boolean = false) {
        checkPage(page)
        val cursor = page.getValue("liveCursor").jsonObject
        check(page.text("epoch") == cursor.text("epoch"))
        current = merge(null, page, page, cursor, gap = gap)
    }

    fun reconcileRequests(requests: List<ChatRequest>) {
        val old = checkNotNull(current)
        val active = requests.filter { it.id in old.prompts }
        current = old.copy(requests = active,
            state = if (active.any { it.approval }) AgentState.AWAITING_APPROVAL else old.state)
    }

    fun older(page: JsonObject, expected: JsonObject) {
        checkPage(page)
        val old = checkNotNull(current)
        if (old.before != expected || page.text("epoch") != old.epoch) throw ChatTargetLost()
        current = merge(old, page, page, old.cursor(), older = true)
    }

    fun after(page: JsonObject): Boolean {
        checkPage(page)
        val old = checkNotNull(current)
        val cursor = page.getValue("liveCursor").jsonObject
        if (page["hasNewer"] == JsonPrimitive(true) || old.epoch != cursor.text("epoch") ||
            old.epoch != page.text("epoch") || cursor.number("sequence") < old.sequence) return false
        current = merge(old, page, page, cursor)
        return true
    }

    fun batch(event: JsonObject) {
        if (event.text("sessionId") != id) throw ChatTargetLost()
        val old = checkNotNull(current)
        val batch = event.getValue("batch").jsonObject
        val cursor = batch.getValue("cursor").jsonObject
        if (cursor.text("epoch") != old.epoch) throw ChatTargetLost()
        if (cursor.number("sequence") < old.sequence) return
        current = merge(old, batch, event, cursor)
    }

    private fun merge(old: ChatHistory?, changes: JsonObject, meta: JsonObject, cursor: JsonObject,
                      older: Boolean = false, gap: Boolean = false): ChatHistory {
        val rows = old?.items.orEmpty().associateByTo(linkedMapOf()) { it.id }
        val removed = old?.removed.orEmpty().toMutableSet()
        for (key in (changes["removedItemIds"] as? JsonArray).orEmpty()) {
            removed.add(key.jsonPrimitive.content)
            rows.remove(key.jsonPrimitive.content)
        }
        for (raw in changes.getValue("items").jsonArray) {
            val item = chatItem(raw.jsonObject) ?: continue
            val prior = rows[item.id]
            if (item.id !in removed && (prior == null || !older &&
                    (item.revision > prior.revision || item.revision == prior.revision && item.sequence >= prior.sequence))) {
                rows[item.id] = item
            }
        }
        val items = rows.values.sortedBy { it.sequence }
        val prompts = if (older) old!!.prompts else (meta["actionablePromptIds"] as? JsonArray)
            ?.map { it.jsonPrimitive.content } ?: old?.prompts.orEmpty()
        val turn = if (!older && "latestTurn" in meta) (meta["latestTurn"] as? JsonObject)?.get("turn") as? JsonObject
            else old?.turn
        val working = if (older) old!!.working else (meta["working"] as? JsonPrimitive)?.booleanOrNull ?: old?.working ?: false
        val active = turn?.takeIf { it.text("state") in setOf("running", "in_progress", "active") }
        val state = when {
            prompts.any { rows[it]?.role == ChatRole.APPROVAL } -> AgentState.AWAITING_APPROVAL
            prompts.isNotEmpty() -> AgentState.AWAITING_INPUT
            working -> AgentState.RUNNING
            items.lastOrNull()?.id?.startsWith("orca:stop%3A") == true -> AgentState.STOPPED
            turn?.text("state") in setOf("interrupted", "aborted") -> AgentState.STOPPED
            turn?.text("state") == "completed" -> chatOutcome(turn.text("outcome"))
            else -> OrcaInventory.normalizeAgentState(turn?.text("state"))
        }
        val paging = older || old == null
        val more = if (paging) meta["hasOlder"] == JsonPrimitive(true) else old!!.hasOlder
        val before = if (!more) null else if (paging) meta.getValue("window").jsonObject.getValue("nextCursor").jsonObject
            else old!!.before
        if (before != null) {
            check(before.text("epoch") == cursor.text("epoch"))
            if (older) check(before.number("sequence") < old!!.before!!.number("sequence"))
        }
        val fence = if (older) old!!.fence else meta.text("fence")?.toLongOrNull() ?: old?.fence ?: 0
        return ChatHistory(items, state, more, System.currentTimeMillis(), gap || old?.gap == true,
            active?.text("turnId")?.takeIf { working }, cursor.getValue("epoch").jsonPrimitive.content,
            cursor.number("sequence"), before, fence, removed, working, prompts, turn,
            old?.requests.orEmpty().filter { it.id in prompts },
            if (older) old!!.deliveries else {
                val evidence = old?.deliveries.orEmpty().toMutableMap()
                if ("queuedMessages" in meta) evidence.entries.removeAll { it.value == Delivery.QUEUED }
                evidence.putAll(deliveryEvidence(changes))
                if (changes !== meta) evidence.putAll(deliveryEvidence(meta))
                // Some batches only publish the promoted user row, without a queue delta.
                for (item in items) if (item.role == ChatRole.USER && item.id.startsWith("orca:")) {
                    val id = item.id.removePrefix("orca:")
                    if (evidence[id] != Delivery.FAILED) evidence[id] = Delivery.RECORDED
                }
                evidence
            })
    }
}
