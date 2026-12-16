package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*

data class OrcaInventoryResult(
    val snapshot: InventorySnapshot,
    val capabilities: BackendCapabilities,
    val serverIdentity: ServerIdentity
)

/**
 * Fetches and normalizes Orca Server inventory (projects, worktrees, terminals, agents)
 * over an authenticated Mobile RPC session.
 */
object OrcaInventory {
    const val MIN_PROTOCOL_VERSION = 2
    const val MAX_PROTOCOL_VERSION = 3
    val VERIFIED_VERSIONS = setOf("1.4.300", "1.4.309")

    fun fetch(
        rpc: MobileClient.Rpc,
        profileId: String,
        serverPublicKey: String,
        runtimeId: String,
        now: Long = System.currentTimeMillis()
    ): OrcaInventoryResult {
        val status = rpc.call("status.get").jsonObject
        val protocolVersion = (status["protocolVersion"] as? JsonPrimitive)?.intOrNull ?: 0
        val appVersion = (status["appVersion"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        if (protocolVersion !in MIN_PROTOCOL_VERSION..MAX_PROTOCOL_VERSION) {
            throw OrcaIncompatibleVersionException(protocolVersion, appVersion)
        }
        val caps = (status["capabilities"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            .orEmpty()
        val hostDescriptor = (status["hostDescriptor"] as? JsonPrimitive)?.contentOrNull
            ?: ((status["hostDescriptor"] as? JsonObject)?.get("hostname") as? JsonPrimitive)?.contentOrNull

        val terminalsJson = rpc.call("terminal.list").jsonObject
        val worktreesJson = runCatching { rpc.call("worktree.list") }.getOrNull()
        val projectsJson = runCatching { rpc.call("project.list") }.getOrNull()
        val psJson = runCatching { rpc.call("worktree.ps") }.getOrNull()
        val agentsJson = runCatching { rpc.call("agent.list") }.getOrNull()

        val workspaces = parseWorkspaces(worktreesJson, projectsJson, terminalsJson, runtimeId)
        val workspaceById = workspaces.associateBy { it.id }
        val stateByHandle = parseStates(psJson, agentsJson)

        val terminals = (terminalsJson["terminals"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val handle = (obj["handle"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val execHostId = (obj["executionHostId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val execHost = ExecutionHostRef(
                id = execHostId.ifEmpty { "local" },
                isLocalServer = isLocalExecutionHost(execHostId, runtimeId)
            )
            val worktreeId = (obj["worktreeId"] as? JsonPrimitive)?.contentOrNull
            val workspace = worktreeId?.let { workspaceById[it] }
            val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: handle
            val branch = (obj["branch"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val subtitle = listOfNotNull(workspace?.name, branch).distinct().joinToString(" · ").ifEmpty { null }
            val incarnationId = (obj["incarnationId"] as? JsonPrimitive)?.contentOrNull
            val ptyId = (obj["ptyId"] as? JsonPrimitive)?.contentOrNull
            val tabId = (obj["tabId"] as? JsonPrimitive)?.contentOrNull
            val leafId = (obj["leafId"] as? JsonPrimitive)?.contentOrNull
            val stableId = listOfNotNull(incarnationId, handle).first()
            val writable = ((obj["writable"] as? JsonPrimitive)?.booleanOrNull ?: true) && execHost.isLocalServer
            val orphaned = (obj["orphaned"] as? JsonPrimitive)?.booleanOrNull ?: false
            val (agentState, rawState) = stateByHandle[handle]
                ?: (AgentState.UNKNOWN to null)

            InventoryItem(
                ref = SessionRef(
                    backend = BackendKind.ORCA,
                    profileId = profileId,
                    runtimeId = runtimeId,
                    executionHost = execHost,
                    workspaceId = worktreeId,
                    kind = SessionKind.TERMINAL,
                    stableId = stableId,
                    handle = handle,
                    incarnationId = incarnationId,
                    ptyId = ptyId,
                    tabId = tabId,
                    leafId = leafId
                ),
                title = title,
                subtitle = subtitle,
                workspace = workspace,
                state = agentState,
                rawState = rawState,
                updatedAt = (obj["lastOutputAt"] as? JsonPrimitive)?.longOrNull ?: now,
                writable = writable,
                orphaned = orphaned
            )
        }

        val capabilities = BackendCapabilities(
            supported = caps,
            terminalAttach = true,
            terminalCreate = true,
            nativeChat = "agent-session.structured.v1" in caps || "agent-session.send-recorded.v1" in caps
        )
        val snapshot = InventorySnapshot(
            backend = BackendKind.ORCA,
            profileId = profileId,
            runtimeId = runtimeId,
            serverPublicKey = serverPublicKey,
            serverVersion = appVersion,
            protocolVersion = protocolVersion,
            unverifiedVersion = appVersion.isNotEmpty() && appVersion !in VERIFIED_VERSIONS,
            items = terminals,
            workspaces = workspaces,
            updatedAt = now,
            complete = true
        )
        return OrcaInventoryResult(
            snapshot = snapshot,
            capabilities = capabilities,
            serverIdentity = ServerIdentity(serverPublicKey, runtimeId, hostDescriptor)
        )
    }

    internal fun isLocalExecutionHost(executionHostId: String, runtimeId: String): Boolean =
        executionHostId.isBlank() || executionHostId == "local" || executionHostId == runtimeId

    internal fun normalizeAgentState(raw: String?): AgentState {
        val value = raw?.trim()?.lowercase() ?: return AgentState.UNKNOWN
        return when {
            value in setOf("running", "busy", "working", "thinking", "in_progress", "streaming") -> AgentState.RUNNING
            value in setOf("awaiting_approval", "approval", "needs_approval", "permission") -> AgentState.AWAITING_APPROVAL
            value in setOf("awaiting_input", "waiting", "question", "needs_input", "needs_you", "attention") -> AgentState.AWAITING_INPUT
            value in setOf("completed", "done", "finished", "succeeded") -> AgentState.COMPLETED
            value in setOf("failed", "error", "crashed") -> AgentState.FAILED
            value in setOf("stopped", "exited", "closed", "cancelled", "canceled") -> AgentState.STOPPED
            value in setOf("idle", "ready") -> AgentState.IDLE
            else -> AgentState.UNKNOWN
        }
    }

    private fun parseWorkspaces(
        worktreesJson: JsonElement?,
        projectsJson: JsonElement?,
        terminalsJson: JsonObject,
        runtimeId: String
    ): List<WorkspaceRef> {
        val map = linkedMapOf<String, WorkspaceRef>()

        fun addWorkspace(obj: JsonObject) {
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["worktreeId"] as? JsonPrimitive)?.contentOrNull
                ?: return
            val path = (obj["path"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["worktreePath"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
                ?: id
            val projectId = (obj["projectId"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["repoId"] as? JsonPrimitive)?.contentOrNull
            val branch = (obj["branch"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val execId = (obj["executionHostId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            map[id] = WorkspaceRef(
                id = id,
                projectId = projectId,
                name = name,
                path = path,
                branch = branch,
                executionHost = ExecutionHostRef(execId.ifEmpty { "local" }, isLocalExecutionHost(execId, runtimeId))
            )
        }

        fun extractArrays(el: JsonElement?) {
            when (el) {
                is JsonArray -> el.forEach { (it as? JsonObject)?.let(::addWorkspace) }
                is JsonObject -> {
                    (el["worktrees"] as? JsonArray)?.forEach { (it as? JsonObject)?.let(::addWorkspace) }
                    (el["projects"] as? JsonArray)?.forEach { proj ->
                        val p = proj as? JsonObject ?: return@forEach
                        (p["worktrees"] as? JsonArray)?.forEach { (it as? JsonObject)?.let(::addWorkspace) }
                    }
                }
                else -> Unit
            }
        }

        extractArrays(projectsJson)
        extractArrays(worktreesJson)

        // Backfill any workspace referenced by a terminal that was not returned in worktree.list.
        (terminalsJson["terminals"] as? JsonArray).orEmpty().forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            val wid = (obj["worktreeId"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            if (wid !in map) addWorkspace(obj)
        }
        return map.values.toList()
    }

    private fun parseStates(
        psJson: JsonElement?,
        agentsJson: JsonElement?
    ): Map<String, Pair<AgentState, String?>> {
        val result = linkedMapOf<String, Pair<AgentState, String?>>()

        fun inspectObject(obj: JsonObject) {
            val handle = (obj["terminalHandle"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["terminal"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["handle"] as? JsonPrimitive)?.contentOrNull
            val raw = (obj["status"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["state"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["activityState"] as? JsonPrimitive)?.contentOrNull
            if (handle != null && raw != null) {
                val normalized = normalizeAgentState(raw)
                val existing = result[handle]?.first
                // Prefer higher-urgency signals (attention/running) over idle/unknown.
                if (existing == null || priority(normalized) > priority(existing)) {
                    result[handle] = normalized to raw
                }
            }
            obj.values.forEach { child ->
                when (child) {
                    is JsonArray -> child.forEach { (it as? JsonObject)?.let(::inspectObject) }
                    is JsonObject -> inspectObject(child)
                    else -> Unit
                }
            }
        }

        listOfNotNull(psJson, agentsJson).forEach { el ->
            when (el) {
                is JsonObject -> inspectObject(el)
                is JsonArray -> el.forEach { (it as? JsonObject)?.let(::inspectObject) }
                else -> Unit
            }
        }
        return result
    }

    private fun priority(state: AgentState): Int = when (state) {
        AgentState.AWAITING_APPROVAL -> 6
        AgentState.AWAITING_INPUT -> 5
        AgentState.FAILED -> 4
        AgentState.RUNNING -> 3
        AgentState.COMPLETED -> 2
        AgentState.IDLE, AgentState.STOPPED -> 1
        AgentState.UNKNOWN -> 0
    }
}
