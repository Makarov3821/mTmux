package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*

data class OrcaInventoryResult(
    val snapshot: InventorySnapshot,
    val capabilities: BackendCapabilities,
    val serverIdentity: ServerIdentity,
    val links: List<ChatLink> = emptyList()
)

/**
 * Fetches and normalizes Orca Server inventory (projects, worktrees, terminals, agents)
 * over an authenticated Mobile RPC session.
 */
object OrcaInventory {
    const val MIN_PROTOCOL_VERSION = 2
    const val MAX_PROTOCOL_VERSION = 3
    // Orca 1.x advertises feature support separately. A patch release does not
    // need a new app build, but an unknown major or wire protocol must fail closed.
    private val supportedVersion = Regex("""1\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?""")

    fun supportsVersion(version: String?): Boolean = version != null && supportedVersion.matches(version)

    internal fun checkProtocol(status: JsonObject) {
        val version = (status["protocolVersion"] as? JsonPrimitive)?.intOrNull ?: 0
        val app = (status["appVersion"] as? JsonPrimitive)?.contentOrNull
        if (version !in MIN_PROTOCOL_VERSION..MAX_PROTOCOL_VERSION || !supportsVersion(app))
            throw OrcaIncompatibleVersionException(version, app.orEmpty())
    }

    internal fun supportsOrderedInput(status: JsonObject) =
        status["capabilities"]?.jsonArray?.contains(JsonPrimitive("terminal.ordered-input.v1")) == true

    // These RPCs accept an increasing limit, without a cursor. Replace the entire response
    // on each expansion to avoid combining pages from different topology revisions.
    internal fun listAll(key: String, request: (Int) -> JsonObject): JsonObject {
        var limit = 200
        while (true) {
            val response = request(limit)
            val size = response.getValue(key).jsonArray.size
            val total = response["totalCount"]?.jsonPrimitive?.intOrNull ?: size
            if ((response["truncated"] != JsonPrimitive(true) && total <= size) || limit >= 10_000 || size < limit)
                return response
            limit = maxOf(limit * 2, total).coerceAtMost(10_000)
        }
    }

    internal fun complete(response: JsonElement?, key: String): Boolean {
        val obj = response as? JsonObject ?: return false
        val items = obj[key] as? JsonArray ?: return false
        return obj["truncated"] != JsonPrimitive(true) &&
            (obj["totalCount"]?.jsonPrimitive?.intOrNull ?: items.size) <= items.size &&
            (obj["hostScope"] as? JsonObject)?.get("omittedHostIds")?.jsonArray.isNullOrEmpty()
    }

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
        val caps = (status["capabilities"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            .orEmpty()
        val hostDescriptor = (status["hostDescriptor"] as? JsonPrimitive)?.contentOrNull
            ?: ((status["hostDescriptor"] as? JsonObject)?.get("hostname") as? JsonPrimitive)?.contentOrNull

        val terminalsJson = listAll("terminals") { limit ->
            rpc.call("terminal.list", buildJsonObject {
                put("limit", limit)
                put("includePreview", false)
                put("includeVisualLayouts", false)
            }).jsonObject
        }
        fun optional(block: () -> JsonElement): JsonElement? = try {
            block()
        } catch (error: RpcRejectedException) {
            if (error.code == "runtime_idle_stopped") throw error
            null
        }
        val worktreesJson = optional { listAll("worktrees") { limit ->
            rpc.call("worktree.list", buildJsonObject { put("limit", limit) }).jsonObject
        } }
        val projectsJson = optional { rpc.call("project.list") }
        val psJson = optional { listAll("worktrees") { limit ->
            rpc.call("worktree.ps", buildJsonObject { put("limit", limit) }).jsonObject
        } }
        val agentsJson = optional { rpc.call("agent.list") }

        val workspaces = parseWorkspaces(worktreesJson, projectsJson, terminalsJson, runtimeId, psJson)
        val workspaceById = workspaces.associateBy { it.id }
        val terminalRows = terminalsJson.getValue("terminals").jsonArray
        val stateByHandle = parseStates(psJson, agentsJson, terminalRows)
        val terminalAgents = terminalAgents(terminalRows, psJson, agentsJson)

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
            val writable = obj["writable"] == JsonPrimitive(true) && execHost.isLocalServer && supportsOrderedInput(status)
            val orphaned = obj["orphaned"] == JsonPrimitive(true) || obj["connected"] == JsonPrimitive(false)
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
                    leafId = leafId,
                    agent = terminalAgents[handle]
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

        val supportsChat = OrcaChat.STRUCTURED in caps
        val tabs = if (supportsChat) optional { rpc.call("session.tabs.listAll") } as? JsonObject else null
        val chats = tabs?.let {
            val registered = if ("agent-session.structured.registered-agents.v1" in caps)
                (optional { rpc.call("agentSession.agents") } as? JsonObject)?.let(::registeredChatAgents)
            else null
            chatItems(it, profileId, runtimeId, workspaceById, now, registered ?: listOf("codex", "opencode"))
        }.orEmpty()
        val capabilities = BackendCapabilities(
            supported = caps,
            terminalAttach = "terminal.binary-stream.v1" in caps,
            terminalCreate = "session-tabs.create-terminal-shell.v1" in caps,
            nativeChat = supportsChat && tabs != null
        )
        val snapshot = InventorySnapshot(
            backend = BackendKind.ORCA,
            profileId = profileId,
            runtimeId = runtimeId,
            serverPublicKey = serverPublicKey,
            serverVersion = appVersion,
            protocolVersion = protocolVersion,
            items = terminals + chats,
            workspaces = workspaces,
            updatedAt = now,
            complete = (!supportsChat || tabs?.get("snapshots") is JsonArray && tabs["truncated"] != JsonPrimitive(true)) &&
                complete(terminalsJson, "terminals") && complete(worktreesJson, "worktrees") &&
                complete(projectsJson, "projects") && complete(psJson, "worktrees") && complete(agentsJson, "agents")
        )
        return OrcaInventoryResult(
            snapshot = snapshot,
            capabilities = capabilities,
            serverIdentity = ServerIdentity(serverPublicKey, runtimeId, hostDescriptor),
            links = tabs?.let(ChatLink::bindings).orEmpty()
        )
    }

    internal fun chatItems(
        tabs: JsonObject, profile: String, runtime: String, workspaces: Map<String, WorkspaceRef>, now: Long,
        agents: List<String>
    ): List<InventoryItem> {
        val result = mutableListOf<InventoryItem>()
        for (entry in (tabs["snapshots"] as? JsonArray).orEmpty()) {
            val frame = entry as? JsonObject ?: continue
            val workspace = workspaces[frame.text("worktree")] ?: continue
            for (element in (frame["tabs"] as? JsonArray).orEmpty()) {
                val tab = element as? JsonObject ?: continue
                if (tab.text("type") != "agent-session") continue
                val id = tab.text("sessionId")?.takeIf(OrcaChat.sessionId::matches) ?: continue
                val agent = tab.text("agent")?.takeIf { it in agents } ?: continue
                val status = tab["chatStatus"] as? JsonObject
                val raw = status?.text("state")
                val state = when {
                    raw == "blocked" -> AgentState.AWAITING_APPROVAL
                    raw == "done" -> chatOutcome((status["mainAgent"] as? JsonObject)?.text("outcome"))
                    else -> normalizeAgentState(raw)
                }
                result += InventoryItem(
                    ref = SessionRef(BackendKind.ORCA, profile, runtime, workspace.executionHost,
                        workspace.id, SessionKind.CHAT, id, tabId = tab.text("id"), agent = agent),
                    title = tab.text("title")?.takeIf { it.isNotBlank() } ?: agent,
                    subtitle = "$agent · ${workspace.name}",
                    workspace = workspace, state = state, rawState = raw,
                    writable = workspace.executionHost.isLocalServer && tab["writable"] != JsonPrimitive(false),
                    updatedAt = status?.get("updatedAt")?.jsonPrimitive?.longOrNull ?: now
                )
            }
        }
        // A cloned/ambiguous session ID is never a valid input target.
        return result.groupBy { it.ref.stableId }.values.mapNotNull { it.singleOrNull() }
    }

    internal fun isLocalExecutionHost(executionHostId: String, runtimeId: String): Boolean =
        executionHostId.isBlank() || executionHostId == "local" || executionHostId == runtimeId

    internal fun normalizeAgentState(raw: String?): AgentState {
        val value = raw?.trim()?.lowercase() ?: return AgentState.UNKNOWN
        return when {
            value in setOf("running", "busy", "working", "thinking", "in_progress", "streaming") -> AgentState.RUNNING
            value in setOf("awaiting_approval", "approval", "needs_approval", "permission") -> AgentState.AWAITING_APPROVAL
            value in setOf("awaiting_input", "waiting_for_input", "waiting", "question", "needs_input", "needs_you", "attention") -> AgentState.AWAITING_INPUT
            value in setOf("completed", "done", "finished", "succeeded") -> AgentState.COMPLETED
            value in setOf("failed", "error", "crashed") -> AgentState.FAILED
            value in setOf("stopped", "exited", "closed", "cancelled", "canceled") -> AgentState.STOPPED
            value in setOf("idle", "ready") -> AgentState.IDLE
            else -> AgentState.UNKNOWN
        }
    }

    internal fun parseWorkspaces(
        worktreesJson: JsonElement?,
        projectsJson: JsonElement?,
        terminalsJson: JsonObject,
        runtimeId: String,
        psJson: JsonElement? = null
    ): List<WorkspaceRef> {
        val map = linkedMapOf<String, WorkspaceRef>()
        val summaries = ((psJson as? JsonObject)?.get("worktrees") as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>().groupBy { it.text("worktreeId") }

        val projects = (projectsJson as? JsonObject)?.get("projects") as? JsonArray
        val projectNames = mutableMapOf<String, String>()
        val repoProjects = mutableMapOf<String, MutableSet<String>>()
        projects.orEmpty().forEach { element ->
            val project = element as? JsonObject ?: return@forEach
            val id = project["id"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            project["displayName"]?.jsonPrimitive?.contentOrNull?.let { projectNames[id] = it }
            (project["sourceRepoIds"] as? JsonArray).orEmpty().forEach { repo ->
                repo.jsonPrimitive.contentOrNull?.let { repoProjects.getOrPut(it) { mutableSetOf() }.add(id) }
            }
        }

        fun addWorkspace(obj: JsonObject) {
            val id = (obj["id"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["worktreeId"] as? JsonPrimitive)?.contentOrNull
                ?: return
            val path = (obj["path"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["worktreePath"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            val summary = summaries[id]?.singleOrNull()
            val name = (obj["displayName"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: summary?.text("displayName")?.takeIf { it.isNotBlank() }
                ?: (obj["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: path.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
                ?: id
            val repo = obj.text("repoId") ?: summary?.text("repoId")
            val projectId = obj.text("projectId") ?: repoProjects[repo]?.singleOrNull()
            val branch = (obj.text("branch") ?: summary?.text("branch"))?.takeIf { it.isNotBlank() }
            val execId = ((obj["executionHostId"] ?: obj["hostId"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
            map[id] = WorkspaceRef(
                id = id,
                projectId = projectId,
                projectName = projectNames[projectId]?.takeIf { it.isNotBlank() } ?: summary?.text("repo"),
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

    private fun paneHandles(terminals: JsonArray) = terminals.mapNotNull { el ->
        val term = el as? JsonObject ?: return@mapNotNull null
        val tab = term["tabId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val leaf = term["leafId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        "$tab:$leaf" to (term["handle"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null)
    }.groupBy({ it.first }, { it.second }).mapValues { it.value.singleOrNull() }

    // Only join top-level terminal agents. Subagents and chats can share a parent pane.
    internal fun terminalAgents(terminals: JsonArray, ps: JsonElement?, agents: JsonElement?): Map<String, String> {
        val byPane = paneHandles(terminals)
        val matches = mutableMapOf<String, MutableSet<String>>()
        fun collect(rows: JsonElement?, key: String) {
            for (row in (rows as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                if (row.text("parentPaneKey") != null || row.text("kind") == "chat") continue
                val handle = row.text("terminalHandle") ?: byPane[row.text("paneKey")] ?: continue
                val agent = row.text(key)?.takeIf(OrcaChat.agentId::matches) ?: continue
                matches.getOrPut(handle) { mutableSetOf() }.add(agent)
            }
        }
        ((ps as? JsonObject)?.get("worktrees") as? JsonArray).orEmpty().forEach {
            collect((it as? JsonObject)?.get("agents"), "agentType")
        }
        collect((agents as? JsonObject)?.get("agents"), "agent")
        return terminals.filterIsInstance<JsonObject>().mapNotNull { row ->
            val handle = row.text("handle") ?: return@mapNotNull null
            val agent = row.text("agentIdentity")?.takeIf(OrcaChat.agentId::matches)
                ?: matches[handle]?.singleOrNull() ?: return@mapNotNull null
            handle to agent
        }.toMap()
    }

    internal fun parseStates(
        psJson: JsonElement?,
        agentsJson: JsonElement?,
        terminals: JsonArray
    ): Map<String, Pair<AgentState, String?>> {
        val result = linkedMapOf<String, Pair<AgentState, String?>>()

        val byPane = paneHandles(terminals)

        fun inspectObject(obj: JsonObject) {
            val handle = (obj["terminalHandle"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["terminal"] as? JsonPrimitive)?.contentOrNull
                ?: (obj["handle"] as? JsonPrimitive)?.contentOrNull
                ?: byPane[(obj["paneKey"] as? JsonPrimitive)?.contentOrNull]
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
