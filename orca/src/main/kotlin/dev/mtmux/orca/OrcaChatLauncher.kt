package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*
import java.util.UUID

data class ChatModel(val id: String, val label: String, val efforts: Map<String, String>)
data class LaunchChoices(val models: List<ChatModel>, val fullAccess: Boolean)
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
        val row = entry.jsonObject
        val id = row.text("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val levels = if (!efforts) emptyMap() else (row["efforts"] as? JsonArray).orEmpty()
            .mapNotNull level@{ element ->
                val value = element.jsonObject.text("value")?.takeIf { it.isNotBlank() } ?: return@level null
                value to (element.jsonObject.text("label") ?: value)
            }.toMap()
        ChatModel(id, row.text("label")?.takeIf { it.isNotBlank() } ?: id, levels)
    }.distinctBy { it.id }

data class LaunchId(val session: String, val message: String?) {
    companion object {
        fun fresh(withMessage: Boolean) = LaunchId(UUID.randomUUID().toString(),
            if (withMessage) OrcaChat.operationId() else null)
    }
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

    private fun MobileClient.Rpc.checkChoices(work: WorkspaceRef, agent: String, models: Boolean): LaunchChoices {
        require(agent in OrcaChat.agents)
        val supported = inventory(work).capabilities.supported
        if (!supported.containsAll(listOf(OrcaChat.STRUCTURED, launch, "agent-session.create-options.v1",
                "agent-session.permission-modes.v1", "agent-session.send-recorded.v1"))) throw ChatRefused()
        val agents = call("agentSession.agents").jsonObject.getValue("agents").jsonArray
        if (agents.none { it.jsonObject.text("agent") == agent }) throw ChatRefused()
        val target = buildJsonObject {
            put("worktree", work.id)
            put("agent", agent)
        }
        val support = call("agentSession.createSupport", target).jsonObject
        if (support["supported"] != JsonPrimitive(true)) throw ChatRefused()
        val seed = support["seedOptions"] as? JsonObject
        val catalog = if (models && "agent-session.coherent-model-catalog.v1" in supported) {
            try {
                val reply = call("agentSession.modelCatalog", buildJsonObject {
                    target.forEach { (key, value) -> put(key, value) }
                    put("waitForListing", true)
                }).jsonObject
                chatModels(reply, efforts in supported)
            } catch (_: RpcRejectedException) { emptyList() }
        } else emptyList()
        guard()
        return LaunchChoices(catalog, seed?.text("permissionMode") == "full-access")
    }

    fun choices(work: WorkspaceRef, agent: String) =
        client.connected(device, caps) { it.checkChoices(work, agent, true) }

    fun create(work: WorkspaceRef, agent: String, id: LaunchId, options: LaunchOptions, text: String,
               beforeSubmit: () -> Unit): InventoryItem {
        require(text.length <= 65536 && (id.message != null) == text.isNotBlank())
        val target = ChatTarget(work.id, agent, id.session)
        return client.connected(device, caps) { rpc ->
            val selected = options.fields(rpc.checkChoices(work, agent, options.model != null))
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
