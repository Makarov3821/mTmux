package dev.mtmux

import android.content.Context
import android.content.SharedPreferences
import dev.mtmux.core.*
import kotlinx.serialization.json.*
import java.io.File

/**
 * File-backed Orca inventory cache isolated from SharedPreferences("server-profiles").
 * Enforces authGeneration checks so late async callbacks after auth removal/revocation
 * cannot resurrect cleared cache data.
 */
class OrcaInventoryCache internal constructor(
    private val cacheDir: File,
    private val refreshPrefs: SharedPreferences
) {
    constructor(context: Context) : this(
        File(context.filesDir, "orca-cache"),
        context.getSharedPreferences("orca-refresh", Context.MODE_PRIVATE)
    )

    private val lock = OrcaStorageLock

    private fun fileFor(profileId: String): File {
        val safe = profileId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(cacheDir, "$safe.json")
    }

    fun read(profileId: String, expectedAuthGeneration: Long, expectedRuntimeId: String? = null): InventorySnapshot? =
        runCatching {
            val file = fileFor(profileId)
            val bytes = synchronized(lock) {
                if (!file.isFile) return null
                file.readText(Charsets.UTF_8)
            }
            val root = Json.parseToJsonElement(bytes).jsonObject
            if (root["profileId"] != JsonPrimitive(profileId)) return null
            if (root["authGeneration"]?.jsonPrimitive?.longOrNull != expectedAuthGeneration) return null
            if (expectedRuntimeId != null && root["runtimeId"] != JsonPrimitive(expectedRuntimeId)) return null
            decodeSnapshot(root)
        }.getOrNull()

    /** Serialize off the shared lock. Recheck the generation at publication time. */
    fun writeIfCurrent(
        profileId: String,
        authGeneration: Long,
        currentGeneration: () -> Long,
        snapshot: InventorySnapshot
    ): Boolean {
        if (!snapshot.complete || snapshot.profileId != profileId || authGeneration != currentGeneration()) return false
        val payload = encodeSnapshot(snapshot, authGeneration).toString()
        return synchronized(lock) {
            if (authGeneration != currentGeneration()) return false
            cacheDir.mkdirs()
            val target = fileFor(profileId)
            val tmp = File(cacheDir, "${target.name}.tmp")
            try {
                tmp.writeText(payload, Charsets.UTF_8)
                tmp.renameTo(target)
            } finally {
                tmp.delete()
            }
        }
    }

    fun clear(profileId: String) {
        synchronized(lock) {
            fileFor(profileId).delete()
            File(cacheDir, "${fileFor(profileId).name}.tmp").delete()
            refreshPrefs.edit().remove("probe:$profileId").apply()
        }
    }

    fun shouldRefresh(profileId: String, routeRevision: String, now: Long = System.currentTimeMillis()): Boolean {
        val raw = refreshPrefs.getString("probe:$profileId", null) ?: return true
        val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return true
        if (obj["route"]?.jsonPrimitive?.contentOrNull != routeRevision) return true
        return AutomaticRefreshPolicy.intervalElapsed(obj["time"]?.jsonPrimitive?.longOrNull ?: 0L, now)
    }

    fun markAttempt(profileId: String, routeRevision: String, now: Long = System.currentTimeMillis()) {
        refreshPrefs.edit()
            .putString(
                "probe:$profileId",
                buildJsonObject { put("route", routeRevision); put("time", now) }.toString()
            )
            .apply()
    }

    private fun encodeSnapshot(s: InventorySnapshot, authGeneration: Long): JsonObject = buildJsonObject {
        put("v", 1)
        put("authGeneration", authGeneration)
        put("profileId", s.profileId)
        put("runtimeId", s.runtimeId.orEmpty())
        put("serverPublicKey", s.serverPublicKey.orEmpty())
        put("serverVersion", s.serverVersion.orEmpty())
        put("protocolVersion", s.protocolVersion ?: 0)
        put("unverifiedVersion", s.unverifiedVersion)
        put("updatedAt", s.updatedAt)
        put("complete", s.complete)
        put("identityConflict", s.identityConflict)
        putJsonArray("workspaces") {
            s.workspaces.forEach { w ->
                addJsonObject {
                    put("id", w.id)
                    put("projectId", w.projectId.orEmpty())
                    put("projectName", w.projectName.orEmpty())
                    put("name", w.name)
                    put("path", w.path)
                    put("branch", w.branch.orEmpty())
                    put("execHostId", w.executionHost.id)
                    put("execLocal", w.executionHost.isLocalServer)
                }
            }
        }
        putJsonArray("items") {
            s.items.forEach { item ->
                addJsonObject {
                    put("stableId", item.ref.stableId)
                    put("kind", item.ref.kind.name)
                    put("agent", item.ref.agent.orEmpty())
                    put("handle", item.ref.handle.orEmpty())
                    put("incarnationId", item.ref.incarnationId.orEmpty())
                    put("ptyId", item.ref.ptyId.orEmpty())
                    put("tabId", item.ref.tabId.orEmpty())
                    put("leafId", item.ref.leafId.orEmpty())
                    put("workspaceId", item.ref.workspaceId.orEmpty())
                    put("execHostId", item.ref.executionHost?.id.orEmpty())
                    put("execLocal", item.ref.executionHost?.isLocalServer ?: true)
                    // Automatic chat titles can contain prompt text.
                    put("title", if (item.ref.kind == SessionKind.CHAT) item.ref.chatLabel() else item.title)
                    put("subtitle", item.subtitle.orEmpty())
                    put("state", item.state.name)
                    put("rawState", item.rawState.orEmpty())
                    put("updatedAt", item.updatedAt)
                    put("writable", item.writable)
                    put("orphaned", item.orphaned)
                }
            }
        }
    }

    private fun decodeSnapshot(j: JsonObject): InventorySnapshot {
        val profileId = j.getValue("profileId").jsonPrimitive.content
        val runtimeId = j["runtimeId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        val workspaces = (j["workspaces"] as? JsonArray).orEmpty().map { el ->
            val w = el.jsonObject
            WorkspaceRef(
                id = w.getValue("id").jsonPrimitive.content,
                projectName = w["projectName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() },
                projectId = w["projectId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() },
                name = w.getValue("name").jsonPrimitive.content,
                path = w["path"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                branch = w["branch"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() },
                executionHost = ExecutionHostRef(
                    id = w["execHostId"]?.jsonPrimitive?.contentOrNull.orEmpty().ifEmpty { "local" },
                    isLocalServer = w["execLocal"]?.jsonPrimitive?.booleanOrNull ?: true
                )
            )
        }
        val wsById = workspaces.associateBy { it.id }
        val items = (j["items"] as? JsonArray).orEmpty().map { el ->
            val it = el.jsonObject
            if (it["kind"] == JsonPrimitive(SessionKind.CHAT.name)) {
                dev.mtmux.orca.ChatTarget(it.getValue("workspaceId").jsonPrimitive.content,
                    it.getValue("agent").jsonPrimitive.content, it.getValue("stableId").jsonPrimitive.content)
            }
            val wid = it["workspaceId"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() }
            InventoryItem(
                ref = SessionRef(
                    backend = BackendKind.ORCA,
                    profileId = profileId,
                    runtimeId = runtimeId,
                    executionHost = ExecutionHostRef(
                        id = it["execHostId"]?.jsonPrimitive?.contentOrNull.orEmpty().ifEmpty { "local" },
                        isLocalServer = it["execLocal"]?.jsonPrimitive?.booleanOrNull ?: true
                    ),
                    workspaceId = wid,
                    kind = runCatching {
                        SessionKind.valueOf(it["kind"]?.jsonPrimitive?.contentOrNull ?: "TERMINAL")
                    }.getOrDefault(SessionKind.TERMINAL),
                    stableId = it.getValue("stableId").jsonPrimitive.content,
                    agent = it["agent"]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank),
                    authGeneration = j.getValue("authGeneration").jsonPrimitive.long,
                    handle = it["handle"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() },
                    incarnationId = it["incarnationId"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() },
                    ptyId = it["ptyId"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() },
                    tabId = it["tabId"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() },
                    leafId = it["leafId"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() }
                ),
                title = it.getValue("title").jsonPrimitive.content,
                subtitle = it["subtitle"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() },
                workspace = wid?.let { wsById[it] },
                state = runCatching {
                    AgentState.valueOf(it["state"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN")
                }.getOrDefault(AgentState.UNKNOWN),
                rawState = it["rawState"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() },
                updatedAt = it["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                writable = it["writable"]?.jsonPrimitive?.booleanOrNull ?: true,
                orphaned = it["orphaned"]?.jsonPrimitive?.booleanOrNull ?: false
            )
        }
        return InventorySnapshot(
            backend = BackendKind.ORCA,
            profileId = profileId,
            runtimeId = runtimeId,
            serverPublicKey = j["serverPublicKey"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() },
            serverVersion = j["serverVersion"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() },
            protocolVersion = j["protocolVersion"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 },
            unverifiedVersion = j["unverifiedVersion"]?.jsonPrimitive?.booleanOrNull ?: false,
            items = items,
            workspaces = workspaces,
            updatedAt = j["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            complete = j["complete"]?.jsonPrimitive?.booleanOrNull ?: true,
            identityConflict = j["identityConflict"]?.jsonPrimitive?.booleanOrNull ?: false
        )
    }
}
