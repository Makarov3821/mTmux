package dev.mtmux

import dev.mtmux.core.PaneBinding
import org.json.JSONObject

/** In-memory selection, including attempts that have not connected successfully yet. */
data class TaskConnection(val profile: ServerProfile, val task: RecentTask?) {
    fun matches(current: ServerProfile): Boolean {
        val base = profile.id == current.id && profile.host == current.host &&
            profile.port == current.port && profile.user == current.user &&
            profile.routeContext() == current.routeContext()
        return if (task?.isOrca == true) base && current.enableOrca else base && profile.path == current.path && (task?.identity == null || current.enableTmux)
    }
}

/** References an existing credential profile; never stores credentials or terminal text. */
data class RecentTask(
    val profileId: String, val host: String, val port: Int, val user: String, val path: String,
    val hostKey: String, val identity: String?, val sessionName: String, val windowName: String,
    val usedAt: Long = System.currentTimeMillis(), val route: String = "",
    val backend: String = "tmux", val orcaRuntimeId: String = "", val orcaHandle: String = "",
    val orcaIncarnationId: String = "", val orcaWorktreePath: String = "", val orcaGeneration: Long = 0L,
    val orcaWorkspaceId: String = "", val orcaAgent: String = ""
) {
    val isChat: Boolean get() = backend == "orca-chat"
    val isOrca: Boolean get() = isChat || backend == "orca" && orcaHandle.isNotEmpty()
    internal fun sameOrcaTarget(other: RecentTask): Boolean {
        if (!isOrca || backend != other.backend || profileId != other.profileId ||
            orcaGeneration != other.orcaGeneration || orcaHandle != other.orcaHandle) return false
        if (isChat) return orcaWorkspaceId == other.orcaWorkspaceId && orcaAgent == other.orcaAgent
        return orcaRuntimeId == other.orcaRuntimeId ||
            (orcaIncarnationId.isNotBlank() && orcaIncarnationId == other.orcaIncarnationId)
    }

    val binding: PaneBinding? get() = if (isOrca) null else identity?.let { PaneBinding.parse(it.split(':')[2], it) }
    fun matches(profile: ServerProfile): Boolean {
        val base = profileId == profile.id && host == profile.host && port == profile.port &&
            user == profile.user && route == profile.routeContext()
        return if (isOrca) base && profile.enableOrca else base && path == profile.path && (identity == null || profile.enableTmux)
    }
    fun encode(): String = JSONObject().put("profile", profileId).put("host", host).put("port", port)
        .put("user", user).put("path", path).put("hostKey", hostKey).put("identity", identity ?: "")
        .put("sessionName", sessionName).put("windowName", windowName).put("usedAt", usedAt).put("route", route)
        .put("backend", backend).put("orcaRuntimeId", orcaRuntimeId).put("orcaHandle", orcaHandle)
        .put("orcaIncarnationId", orcaIncarnationId).put("orcaWorktreePath", orcaWorktreePath).put("orcaGeneration", orcaGeneration)
        .put("orcaWorkspaceId", orcaWorkspaceId).put("orcaAgent", orcaAgent).toString()
    companion object {
        fun decode(text: String): RecentTask {
            val j = JSONObject(text)
            return RecentTask(
                profileId = j.getString("profile"),
                host = j.getString("host"),
                port = j.getInt("port"),
                user = j.getString("user"),
                path = j.getString("path"),
                hostKey = j.getString("hostKey"),
                identity = j.getString("identity").takeIf { it.isNotEmpty() },
                sessionName = j.getString("sessionName"),
                windowName = j.getString("windowName"),
                usedAt = j.getLong("usedAt"),
                route = j.optString("route", ""),
                backend = j.optString("backend", "tmux"),
                orcaRuntimeId = j.optString("orcaRuntimeId", ""),
                orcaHandle = j.optString("orcaHandle", ""),
                orcaIncarnationId = j.optString("orcaIncarnationId", ""),
                orcaWorktreePath = j.optString("orcaWorktreePath", ""),
                orcaGeneration = j.optLong("orcaGeneration", 0L),
                orcaWorkspaceId = j.optString("orcaWorkspaceId", ""),
                orcaAgent = j.optString("orcaAgent", "")
            ).also {
                if (it.isChat) {
                    require(it.orcaGeneration > 0 && it.orcaRuntimeId.isNotBlank())
                    it.chatKey() // Validate even when restoring a stale or malformed local record.
                }
                it.binding
            }
        }
    }
}
