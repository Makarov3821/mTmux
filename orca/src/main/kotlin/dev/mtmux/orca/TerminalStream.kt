package dev.mtmux.orca

import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One negotiated Orca terminal stream. A snapshot becomes visible only after SnapshotEnd. */
internal class TerminalStream {
    private var streamId: Long? = null
    private var snapshot: JsonObject? = null
    private val text = ByteArrayOutputStream()

    fun bind(id: Long) {
        check(streamId == null && id in 0..0xffffffffL)
        streamId = id
    }

    fun accept(bytes: ByteArray): JsonObject? {
        require(bytes.size >= 16)
        val frame = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(frame.get().toInt() == 0x74 && frame.get().toInt() == 1)
        val opcode = frame.get().toInt()
        require(frame.get().toInt() == 0)
        val id = frame.int.toLong() and 0xffffffffL
        check(id == streamId) { "Unbound terminal stream" }
        val seq = (frame.int.toLong() shl 32) or (frame.int.toLong() and 0xffffffffL)
        fun payload() = bytes.decodeToString(16, bytes.size, throwOnInvalidSequence = true)
        fun event(type: String, fields: JsonObject? = null, content: String? = null) = buildJsonObject {
            fields?.forEach { (key, value) -> put(key, value) }
            put("type", type)
            put("streamId", id)
            put("seq", seq)
            if (content != null) put(if (type == "data") "chunk" else "serialized", content)
        }
        return when (opcode) {
            1 -> event("data", content = payload())
            2 -> {
                check(snapshot == null)
                snapshot = json(payload())
                text.reset()
                null
            }
            3 -> {
                check(snapshot != null && text.size() + frame.remaining() <= 1024 * 1024)
                text.write(bytes, 16, frame.remaining())
                null
            }
            4 -> {
                val meta = checkNotNull(snapshot)
                val type = if (meta["kind"] == JsonPrimitive("resized")) "resized" else "scrollback"
                snapshot = null
                event(type, meta, text.toByteArray().decodeToString(throwOnInvalidSequence = true))
            }
            5 -> event("resized", json(payload()))
            6 -> error("Orca terminal stream error")
            12 -> event("metadata", json(payload()))
            15 -> event("data", content = json(payload()).getValue("data").jsonPrimitive.content)
            else -> error("Unsupported terminal opcode $opcode")
        }
    }
}
