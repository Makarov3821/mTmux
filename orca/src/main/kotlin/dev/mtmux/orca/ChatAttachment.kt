package dev.mtmux.orca

import kotlinx.serialization.json.*
import java.io.InputStream

class ChatUploadFailed : IllegalStateException("Attachment was not sent")

internal data class StoredAttachment(val path: String, val name: String, val image: Boolean)

internal fun documentText(text: String, names: MutableList<String>): String {
    val last = text.substringAfterLast('\n')
    if (!last.startsWith("@\"") || !last.endsWith('"')) return text
    val path = last.drop(2).dropLast(1).replace('\\', '/')
    val parts = path.takeLast(4096).split('/')
    if (parts.size < 3 || parts[parts.size - 3] != "agent-session-attachments" ||
        !parts[parts.size - 2].matches(Regex("[0-9a-fA-F-]{36}"))) return text
    names.add(parts.last())
    return text.substringBeforeLast('\n', "")
}

internal fun messageBody(text: String, attachment: StoredAttachment? = null) = buildJsonObject {
    put("kind", "message")
    put("role", "user")
    putJsonArray("blocks") {
        val content = if (attachment != null && !attachment.image) {
            val path = attachment.path.replace("\"", "\\\"")
            listOf(text, "@\"$path\"").filter(String::isNotBlank).joinToString("\n")
        } else text
        if (content.isNotBlank()) addJsonObject { put("type", "text"); put("text", content) }
        if (attachment?.image == true) addJsonObject {
            put("type", "image-ref")
            put("path", attachment.path)
            put("alt", attachment.name)
        }
    }
}

/** A picked document stays in its provider. Only the bounded transfer buffer lives in the app. */
class ChatAttachment(val name: String, val size: Long, val image: Boolean, private val open: () -> InputStream) {
    companion object { const val LIMIT = 50L * 1024 * 1024 }
    init {
        require(size in 1..LIMIT && name.isNotBlank() && name.length <= 255 && name !in setOf(".", "..") &&
            name.none { it.isISOControl() || it == '/' || it == '\\' || it == '"' })
    }

    private var owner: Pair<String, ChatTarget>? = null
    private var committed: StoredAttachment? = null
    private var unfinished: String? = null

    @Synchronized
    internal fun upload(rpc: MobileClient.Rpc, device: String, target: ChatTarget, current: () -> Boolean,
                        progress: (Long) -> Unit): StoredAttachment {
        fun guard() { if (!current()) throw ChatTargetLost() }
        guard()
        check(owner == null || owner == (device to target))
        owner = device to target
        committed?.let { return it }
        if (image && rpc.call("agentSession.options", buildJsonObject {
                put("sessionId", target.session)
            }).jsonObject["acceptsImages"] != JsonPrimitive(true)) throw ChatRefused()
        fun call(action: String, body: JsonObject) = rpc.call("agentSessionAttachment.upload$action", body).jsonObject
        fun abort(id: String) {
            if (call("Abort", buildJsonObject { put("uploadId", id) })["aborted"] == JsonPrimitive(true))
                unfinished = null
        }
        // An interrupted chunk has no trustworthy next offset. Retire it before starting a fresh transfer.
        unfinished?.let { abort(it); check(unfinished == null) }
        guard()
        val id = checkNotNull(call("Start", buildJsonObject {
            put("sessionId", target.session)
            put("name", name)
            put("byteLength", size)
        }).text("uploadId"))
        unfinished = id
        try {
            open().use { input ->
                val buffer = ByteArray(192 * 1024)
                var offset = 0L
                while (offset < size) {
                    guard()
                    val count = input.read(buffer, 0, minOf(size - offset, buffer.size.toLong()).toInt())
                    check(count > 0)
                    guard()
                    val result = call("Append", buildJsonObject {
                        put("uploadId", id)
                        put("offset", offset)
                        put("contentBase64", buffer.copyOf(count).base64())
                    })
                    offset += count
                    check(result.text("receivedBytes")?.toLongOrNull() == offset)
                    progress(offset)
                }
                check(input.read() == -1)
            }
            guard()
            val result = call("Commit", buildJsonObject { put("uploadId", id) })
            val path = checkNotNull(result.text("path"))
            val stored = checkNotNull(result.text("name"))
            check(result.text("byteLength")?.toLongOrNull() == size && path.length in 1..4096 &&
                path.none(Char::isISOControl) && path.replace('\\', '/').endsWith("/$id/$stored"))
            return StoredAttachment(path, stored, image).also { committed = it; unfinished = null }
        } finally {
            if (unfinished != null) runCatching { abort(id) }
        }
    }
}
