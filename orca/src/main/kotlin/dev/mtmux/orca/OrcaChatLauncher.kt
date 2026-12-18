package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.UUID

data class ChatModel(val id: String, val label: String, val efforts: Map<String, String>)
data class LaunchChoices(val models: List<ChatModel>, val fullAccess: Boolean, val catalogUnavailable: Boolean = false)
data class LaunchForm(val agents: List<String>, val agent: String, val choices: LaunchChoices?)

internal fun registeredChatAgents(reply: JsonObject): List<String> =
    (reply["agents"] as? JsonArray).orEmpty().take(128).mapNotNull { row ->
        ((row as? JsonObject)?.get("agent") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf(OrcaChat.agentId::matches)
    }.distinct()

class LaunchWorkspaceChanged : IllegalStateException("Orca workspace changed")
class LaunchAgentUnavailable(val signInRequired: Boolean) : IllegalStateException("Orca agent unavailable")
class LaunchVersionUnsupported : IllegalStateException("Orca launch version unsupported")

data class LaunchOptions(val model: String? = null, val effort: String? = null, val fullAccess: Boolean = false) {
    internal fun fields(choices: LaunchChoices): JsonObject {
        val selected = model?.let { value -> choices.models.singleOrNull { it.id == value } ?: throw ChatRefused() }
        if (effort != null && selected?.efforts?.containsKey(effort) != true || fullAccess && !choices.fullAccess)
            throw ChatRefused()
        return buildJsonObject {
            put("permissionMode", if (fullAccess) "full-access" else "ask")
            if (model != null) put("model", model)
            if (effort != null) put("effort", effort)
        }
    }
}

internal fun chatModels(catalog: JsonObject, efforts: Boolean): List<ChatModel> =
    (catalog["models"] as? JsonArray).orEmpty().mapNotNull { entry ->
        val row = entry as? JsonObject ?: return@mapNotNull null
        val id = row.text("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val levels = if (!efforts) emptyMap() else (row["efforts"] as? JsonArray).orEmpty()
            .mapNotNull level@{ element ->
                val levelRow = element as? JsonObject ?: return@level null
                val value = levelRow.text("value")?.takeIf { it.isNotBlank() } ?: return@level null
                value to (levelRow.text("label") ?: value)
            }.toMap()
        ChatModel(id, row.text("label")?.takeIf { it.isNotBlank() } ?: id, levels)
    }.distinctBy { it.id }

data class LaunchId(val session: String, val message: String?) {
    companion object {
        fun fresh(withMessage: Boolean) = LaunchId(UUID.randomUUID().toString(),
            if (withMessage) OrcaChat.operationId() else null)
    }
}

// On timeout the stream may still receive a late reply. Default launches use a fresh connection,
// and an explicit selection always fails validation against the empty catalog before any write.
internal fun LaunchChoices.withCatalog(efforts: Boolean, fetch: () -> JsonElement): LaunchChoices {
    val reply = try {
        fetch() as? JsonObject
    } catch (error: Exception) {
        if (error !is RpcRejectedException && error !is IOException) throw error
        null
    }
    when ((reply?.get("unavailable") as? JsonObject)?.text("reason")) {
        "notSignedIn" -> throw LaunchAgentUnavailable(signInRequired = true)
        "cliMissing" -> throw LaunchAgentUnavailable(signInRequired = false)
    }
    if (reply?.get("models") !is JsonArray) return copy(catalogUnavailable = true)
    return copy(models = chatModels(reply, efforts))
}

internal fun verifyLaunchWorkspace(listing: JsonObject, work: WorkspaceRef, runtime: String) {
    if (!work.executionHost.isLocalServer || !OrcaInventory.complete(listing, "worktrees")) throw LaunchWorkspaceChanged()
    val row = listing.getValue("worktrees").jsonArray.singleOrNull {
        (it as? JsonObject)?.text("id") == work.id
    } as? JsonObject ?: throw LaunchWorkspaceChanged()
    val host = row.text("executionHostId") ?: row.text("hostId") ?: "local"
    if (row.text("path") != work.path || work.path.isBlank() || host.ifEmpty { "local" } != work.executionHost.id ||
        !OrcaInventory.isLocalExecutionHost(host, runtime)) throw LaunchWorkspaceChanged()
}

/** Creation and recovery are separate operations. Looking up a lost receipt never starts another owner. */
class OrcaChatLauncher(
    private val client: MobileClient, private val device: MobileDevice, private val profile: String,
    private val runtime: String, private val generation: Long, private val current: () -> Boolean
) {
    private val launch = "agent-session.structured.client-launch-mode.v1"
    private val efforts = "agent-session.model-catalog.model-efforts.v1"
    private val caps = OrcaChat.readCapabilities + listOf(launch, "agent-session.accepted-send.v1",
        "agent-session.coherent-model-catalog.v1", efforts)

    private fun guard() { if (!current()) throw ChatTargetLost() }

    private fun MobileClient.Rpc.inventory(work: WorkspaceRef): OrcaInventoryResult {
        guard()
        val inv = OrcaInventory.fetch(this, profile, device.server, runtime)
        val snapshot = inv.snapshot
        if (!snapshot.complete || snapshot.identityConflict || snapshot.serverVersion !in OrcaInventory.VERIFIED_VERSIONS ||
            !work.executionHost.isLocalServer || snapshot.workspaces.singleOrNull { it.id == work.id }?.let {
                it.executionHost == work.executionHost && it.path == work.path
            } != true) throw ChatTargetLost()
        guard()
        return inv
    }

    // A busy terminal, agent status or project listing is unrelated to launch eligibility.
    // Resolve the exact workspace on the authenticated runtime, again immediately before create.
    private fun MobileClient.Rpc.form(work: WorkspaceRef, requested: String?, models: Boolean,
                                      onProgress: ((LaunchForm) -> Unit)? = null): LaunchForm {
        guard()
        val status = call("status.get").jsonObject
        OrcaInventory.checkProtocol(status)
        if (status.text("appVersion") !in OrcaInventory.VERIFIED_VERSIONS) throw LaunchVersionUnsupported()
        val supported = status.getValue("capabilities").jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
        if (!supported.containsAll(listOf(OrcaChat.STRUCTURED, launch, "agent-session.create-options.v1",
                "agent-session.permission-modes.v1", "agent-session.send-recorded.v1"))) throw ChatRefused()
        val listing = OrcaInventory.listAll("worktrees") { limit ->
            call("worktree.list", buildJsonObject { put("limit", limit) }).jsonObject
        }
        verifyLaunchWorkspace(listing, work, runtime)
        guard()
        val agents = registeredChatAgents(call("agentSession.agents").jsonObject)
        val agent = requested ?: agents.firstOrNull { it == "codex" } ?: agents.firstOrNull() ?: throw ChatRefused()
        if (agent !in agents) throw ChatRefused()
        guard()
        // Keep the picker usable even if the selected provider is slow or unavailable.
        onProgress?.invoke(LaunchForm(agents, agent, null))
        val target = buildJsonObject {
            put("worktree", work.id)
            put("agent", agent)
        }
        val support = try {
            call("agentSession.createSupport", target).jsonObject
        } catch (error: RpcRejectedException) {
            if (error.reason != "structured_agent_session_unsupported") throw error
            return LaunchForm(agents, agent, null)
        }
        if (support["supported"] != JsonPrimitive(true)) return LaunchForm(agents, agent, null)
        val fullAccess = (support["seedOptions"] as? JsonObject)?.text("permissionMode") == "full-access"
        val defaults = LaunchChoices(emptyList(), fullAccess)
        guard()
        if (!models || "agent-session.coherent-model-catalog.v1" !in supported)
            return LaunchForm(agents, agent, defaults)
        onProgress?.invoke(LaunchForm(agents, agent, defaults))
        val choices = defaults.withCatalog(efforts in supported) {
            call("agentSession.modelCatalog", buildJsonObject {
                target.forEach { (key, value) -> put(key, value) }
                put("waitForListing", true)
            })
        }
        guard()
        return LaunchForm(agents, agent, choices)
    }

    fun options(work: WorkspaceRef, preferred: String?, onProgress: (LaunchForm) -> Unit = {}): LaunchForm =
        client.connected(device, caps) { it.form(work, preferred, true, onProgress) }

    fun create(work: WorkspaceRef, agent: String, id: LaunchId, options: LaunchOptions, text: String,
               beforeSubmit: () -> Unit): InventoryItem {
        require(text.length <= 65536 && (id.message != null) == text.isNotBlank())
        val target = ChatTarget(work.id, agent, id.session)
        return client.connected(device, caps) { rpc ->
            val choices = rpc.form(work, agent, options.model != null).choices ?: throw ChatRefused()
            val selected = options.fields(choices)
            val fields = buildJsonObject {
                put("worktree", work.id)
                put("agent", agent)
                put("options", selected)
                if (id.message != null) putJsonObject("firstMessage") {
                    put("clientMessageId", id.message)
                    put("body", messageBody(text))
                }
            }
            val request = chatOperation("create", target.session, fields, null, OrcaChat.operationId())
            guard()
            beforeSubmit()
            guard()
            val reply = rpc.call("agentSession.create", request).jsonObject
            val value = reply["value"] as? JsonObject
            if (reply["ok"] != JsonPrimitive(true) || value?.text("sessionId") != target.session ||
                value.text("fence")?.toLongOrNull()?.let { it > 0 } != true) throw ChatRefused()
            rpc.lookup(work, agent, id)
        }
    }

    fun recover(work: WorkspaceRef, agent: String, id: LaunchId) =
        client.connected(device, caps) { it.lookup(work, agent, id) }

    private fun MobileClient.Rpc.lookup(work: WorkspaceRef, agent: String, id: LaunchId): InventoryItem {
        val item = inventory(work).snapshot.items.singleOrNull {
            it.ref.kind == SessionKind.CHAT && it.ref.stableId == id.session
        } ?: throw ChatTargetLost()
        if (item.ref.agent != agent || item.ref.workspaceId != work.id || item.ref.executionHost != work.executionHost ||
            item.orphaned) throw ChatTargetLost()
        val history = call("agentSession.history", buildJsonObject {
            put("sessionId", id.session)
            put("direction", "tail")
            put("limit", 1)
        }).jsonObject
        if (history["ok"] != JsonPrimitive(true) || history.getValue("page").jsonObject.text("sessionId") != id.session)
            throw ChatTargetLost()
        if (id.message != null && call("agentSession.sendRecorded", buildJsonObject {
                put("sessionId", id.session)
                put("clientMessageId", id.message)
            }).jsonObject["recorded"] != JsonPrimitive(true)) throw ChatRefused()
        guard()
        return item.copy(ref = item.ref.copy(authGeneration = generation))
    }
}
