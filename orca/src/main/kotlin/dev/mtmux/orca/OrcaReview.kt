package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*

enum class ChangeArea { STAGED, UNSTAGED, UNTRACKED, CONFLICT }
data class ChangedFile(
    val path: String, val oldPath: String?, val area: ChangeArea, val status: String,
    val added: Int?, val removed: Int?, val indexOid: String?
)
data class WorkspaceChanges(val branch: String?, val head: String?, val files: List<ChangedFile>, val partial: Boolean)
class ChangesExpired : IllegalStateException("Workspace changed")
enum class LineKind { CONTEXT, ADD, REMOVE }
data class ChangeLine(val kind: LineKind, val text: String, val before: Int?, val after: Int?, val newline: Boolean)
data class FileChanges(
    val lines: List<ChangeLine> = emptyList(), val binary: Boolean = false, val limited: Boolean = false
)

internal fun gitPath(path: String): Boolean = path.isNotBlank() && !path.startsWith('/') &&
    '\u0000' !in path && '\\' !in path && !path.startsWith("~/") && path.getOrNull(1) != ':' &&
    path.split('/').none { it == "." || it == ".." || it.isEmpty() }

internal fun parseChanges(status: JsonObject): WorkspaceChanges {
    val entries = status.getValue("entries").jsonArray
    val files = entries.take(2000).mapNotNull { element ->
        val item = element.jsonObject
        val path = item.text("path")?.takeIf(::gitPath) ?: return@mapNotNull null
        val oldPath = item.text("oldPath")
        if (oldPath != null && !gitPath(oldPath)) return@mapNotNull null
        val area = when (item.text("area")) {
            "staged" -> ChangeArea.STAGED
            "unstaged" -> ChangeArea.UNSTAGED
            "untracked" -> ChangeArea.UNTRACKED
            "conflicted", "conflict" -> ChangeArea.CONFLICT
            else -> return@mapNotNull null
        }
        ChangedFile(path, oldPath, area, item.text("status").orEmpty(),
            item.text("added")?.toIntOrNull(), item.text("removed")?.toIntOrNull(), item.text("indexOid"))
    }
    return WorkspaceChanges(status.text("branch")?.removePrefix("refs/heads/"), status.text("head"), files,
        entries.size != files.size || status["truncated"] == JsonPrimitive(true) ||
            (status.text("totalCount")?.toIntOrNull() ?: 0) > files.size)
}

// Both previews come from this exact diff snapshot. Never read the working copy to show staged text.
internal fun fileChanges(data: JsonObject): FileChanges {
    if (data["tooLarge"] == JsonPrimitive(true) || data["truncated"] == JsonPrimitive(true) ||
        data["largeDiffRenderLimit"] is JsonObject) return FileChanges(limited = true)
    if (data.text("kind") == "binary" || data["originalIsBinary"] == JsonPrimitive(true) ||
        data["modifiedIsBinary"] == JsonPrimitive(true)) return FileChanges(binary = true)
    check(data.text("kind") == "text")
    val before = checkNotNull(data.text("originalContent"))
    val after = checkNotNull(data.text("modifiedContent"))
    if (before.length + after.length > 512 * 1024 || before.count { it == '\n' } + after.count { it == '\n' } > 12000)
        return FileChanges(limited = true)
    // Keep terminators during comparison so an EOF newline is a real edit, not a phantom blank line.
    fun split(s: String) = buildList {
        var start = 0
        while (start < s.length) {
            val end = s.indexOf('\n', start).let { if (it == -1) s.length else it + 1 }
            add(s.substring(start, end))
            start = end
        }
    }
    val a = split(before)
    val b = split(after)
    if (a.any { it.length > 16384 } || b.any { it.length > 16384 }) return FileChanges(limited = true)
    val rows = mutableListOf<ChangeLine>()
    var i = 0
    var j = 0
    fun line(kind: LineKind, value: String, left: Int?, right: Int?) {
        rows.add(ChangeLine(kind, value.removeSuffix("\n"), left, right, value.endsWith('\n')))
    }
    fun same() = line(LineKind.CONTEXT, a[i], ++i, ++j)
    fun remove() = line(LineKind.REMOVE, a[i], ++i, null)
    fun add() = line(LineKind.ADD, b[j], null, ++j)
    while (i < a.size && j < b.size && a[i] == b[j]) same()
    var endA = a.size
    var endB = b.size
    while (endA > i && endB > j && a[endA - 1] == b[endB - 1]) { endA--; endB-- }
    val start = i
    val width = endB - start + 1
    // Bound the longest-common-subsequence matrix. A wide change becomes one replacement block.
    val cells = (endA - start + 1) * width
    val lengths = if (cells <= 1_000_000) IntArray(cells) else null
    fun at(x: Int, y: Int) = (x - start) * width + y - start
    if (lengths != null) {
        for (x in endA - 1 downTo start) for (y in endB - 1 downTo start) {
            val k = at(x, y)
            lengths[k] = if (a[x] == b[y]) lengths[k + width + 1] + 1
                else maxOf(lengths[k + 1], lengths[k + width])
        }
    }
    while (i < endA || j < endB) when {
        i == endA -> add()
        j == endB -> remove()
        a[i] == b[j] -> same()
        lengths == null || lengths[at(i + 1, j)] >= lengths[at(i, j + 1)] -> remove()
        else -> add()
    }
    while (i < a.size) same()
    return FileChanges(rows)
}

class OrcaReview(private val client: MobileClient, private val device: MobileDevice,
                 private val origin: SessionRef, private val current: () -> Boolean) {
    private val work = requireNotNull(origin.workspaceId).also { require(it.isNotBlank()) }

    private fun MobileClient.Rpc.verify() {
        if (!current()) throw ChatTargetLost()
        val snapshot = OrcaInventory.fetch(this, origin.profileId, device.server, requireNotNull(origin.runtimeId)).snapshot
        if (!snapshot.complete || snapshot.identityConflict) throw ChatTargetLost()
        val match = snapshot.items.singleOrNull {
            val ref = it.ref
            ref.kind == origin.kind && ref.workspaceId == work && ref.executionHost?.isLocalServer == true &&
                !it.orphaned && when (ref.kind) {
                    SessionKind.CHAT -> ref.stableId == origin.stableId && ref.agent == origin.agent
                    SessionKind.TERMINAL -> !origin.incarnationId.isNullOrBlank() &&
                        ref.incarnationId == origin.incarnationId && ref.handle == origin.handle
                }
        }
        if (match == null || !current()) throw ChatTargetLost()
    }

    private fun MobileClient.Rpc.status() = parseChanges(call("git.status", buildJsonObject {
        put("worktree", work)
    }).jsonObject)

    fun changes() = client.connected(device, OrcaChat.readCapabilities) {
        it.verify()
        it.status().also { if (!current()) throw ChatTargetLost() }
    }

    fun diff(snapshot: WorkspaceChanges, file: ChangedFile) = client.connected(device, OrcaChat.readCapabilities) { rpc ->
        rpc.verify()
        fun checkVersion() {
            val latest = rpc.status()
            if (latest.head != snapshot.head || latest.branch != snapshot.branch ||
                latest.files.singleOrNull { it.path == file.path && it.area == file.area } != file) throw ChangesExpired()
            if (!current()) throw ChatTargetLost()
        }
        checkVersion()
        val result = try {
            fileChanges(rpc.call("git.diff", buildJsonObject {
                put("worktree", work)
                put("filePath", file.path)
                file.oldPath?.let { put("oldPath", it) }
                put("staged", file.area == ChangeArea.STAGED)
            }).jsonObject)
        } catch (e: RpcRejectedException) {
            if (e.code != "diff_too_large") throw e
            FileChanges(limited = true)
        }
        checkVersion()
        result
    }
}
