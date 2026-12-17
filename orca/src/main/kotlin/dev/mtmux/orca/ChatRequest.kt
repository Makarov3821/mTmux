package dev.mtmux.orca

import kotlinx.serialization.json.*
import java.util.UUID

class ChatRequestExpired : IllegalStateException("Orca request changed")

data class ChatOption(val id: String, val label: String, val description: String?, val intent: String?)
data class ChatTool(
    val name: String, val input: String?, val cwd: String?, val command: String?,
    val state: String?, val output: String?, val truncated: Boolean, val exitCode: Int?
)
data class ChatRequest(
    val id: String, val revision: Long, val approval: Boolean, val title: String, val detail: String?,
    val options: List<ChatOption>, val freeTextId: String?, val state: String?, val chosen: String?,
    val turn: String?
) {
    internal fun fields(option: String?, text: String?): JsonObject = buildJsonObject {
        require(state == "pending" && (option == null) != (text == null))
        put("itemId", id)
        put("expectedRevision", revision)
        if (option != null) {
            require(options.singleOrNull { it.id == option } != null)
            put("optionId", option)
        } else {
            require(!approval && !freeTextId.isNullOrBlank() && !text.isNullOrBlank() && text.length <= 65536)
            putJsonArray("answers") {
                addJsonObject {
                    put("questionId", freeTextId)
                    putJsonArray("optionIds") {}
                    put("other", text)
                }
            }
        }
    }
}

internal fun JsonObject.turnKey() = (get("turnScope") as? JsonObject)?.text("turnItemId")

internal fun JsonObject.tool(): ChatTool {
    val input = get("input")
    val fields = input as? JsonObject
    val output = get("output")
    val result = output as? JsonObject
    return ChatTool(text("name").orEmpty(), input?.takeUnless { it == JsonNull }?.toString(),
        fields?.text("cwd"), fields?.text("command"), text("state"),
        result?.text("head") ?: text("output"), result?.get("truncated") == JsonPrimitive(true),
        text("exitCode")?.toIntOrNull())
}

internal fun request(item: JsonObject): ChatRequest? {
    val body = item["body"] as? JsonObject ?: return null
    val approval = when (body.text("kind")) {
        "question" -> false
        "approval" -> true
        else -> return null
    }
    val resolution = body["resolution"] as? JsonObject
    val options = (body["options"] as? JsonArray).orEmpty().mapNotNull { element ->
        val info = element.jsonObject
        val id = info.text("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        ChatOption(id, info.text("label")?.ifBlank { id } ?: id, info.text("description"), info.text("intent"))
    }
    val selected = resolution?.text("selectedOptionId")
    return ChatRequest(item.getValue("itemId").jsonPrimitive.content, item.getValue("revision").jsonPrimitive.long,
        approval, body.text(if (approval) "title" else "question").orEmpty(), body.text("detail"),
        options.takeIf { it.distinctBy(ChatOption::id).size == it.size }.orEmpty(),
        if (approval) null else body.text("freeTextQuestionId")?.takeIf(String::isNotBlank), resolution?.text("state"),
        options.firstOrNull { it.id == selected }?.label ?: selected ?:
            (resolution?.get("answers") as? JsonArray)?.firstOrNull()?.jsonObject?.text("other"), item.turnKey())
}

internal fun MobileClient.Rpc.currentRequests(id: String) = readRequests(id) { version, cursor ->
    call("agentSession.currentRequests", buildJsonObject {
        put("sessionId", id)
        put("version", version)
        put("cursor", cursor)
    }).jsonObject
}

// Cursors are UTF-16 offsets within one JSON document. A new version invalidates all prior chunks.
internal fun readRequests(session: String, fetch: (String, Int) -> JsonObject): List<ChatRequest> {
    var version = UUID.randomUUID().toString()
    val json = StringBuilder()
    var resets = 0
    while (json.length < 4 * 1024 * 1024) {
        val reply = fetch(version, json.length)
        val marker = reply.getValue("marker").jsonObject
        if (marker.text("sessionId") != session) throw ChatTargetLost()
        val actual = marker.getValue("version").jsonPrimitive.content
        if (reply["restart"] == JsonPrimitive(true)) {
            if (++resets > 4) throw ChatRequestExpired()
            version = actual
            json.setLength(0)
            continue
        }
        if (version != actual) throw ChatRequestExpired()
        val part = reply.getValue("json").jsonPrimitive.content
        check(part.isNotEmpty())
        json.append(part)
        val cursor = reply.getValue("nextCursor")
        if (cursor == JsonNull) return Json.parseToJsonElement(json.toString()).jsonArray.mapNotNull {
            request(it.jsonObject)?.takeIf { row -> row.state == "pending" }
        }
        check(cursor.jsonPrimitive.int == json.length)
    }
    throw ChatRequestExpired()
}

enum class Delivery { SENDING, QUEUED, RECORDED, FAILED, UNKNOWN }

internal fun deliveryEvidence(page: JsonObject): Map<String, Delivery> = buildMap {
    for (element in (page["submissions"] as? JsonArray).orEmpty()) {
        val row = element.jsonObject
        val id = row.text("clientMessageId") ?: continue
        put(id, when (row.text("dispatchState")) {
            "failed", "rejected" -> Delivery.FAILED
            else -> Delivery.RECORDED
        })
    }
    for (element in (page["queuedMessages"] as? JsonArray).orEmpty()) {
        val row = element.jsonObject
        val id = row.text("messageId") ?: continue
        put(id, Delivery.QUEUED)
    }
}
