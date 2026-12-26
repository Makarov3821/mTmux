package dev.mtmux.orca

import dev.mtmux.core.*
import kotlinx.serialization.json.*

data class SessionActivity(val item: InventoryItem, val approvals: List<String>, val completed: String?)

/** Status frames can be partial and have no turn identity. Only use them to invalidate a read. */
class OrcaActivityFeed(
    private val client: MobileClient, private val device: MobileDevice,
    private val profile: String, private val runtime: String
) {
    fun watch(invalidate: (String?) -> Unit) =
        client.connected(device, OrcaChat.readCapabilities + "agent-session.status-feed.v1") { rpc ->
            rpc.call("status.get")
            rpc.followStatus { event ->
                invalidate(if (event.text("type") == "status")
                    (event["session"] as? JsonObject)?.text("sessionId") else null)
            }
        }

    fun read(only: Set<String>? = null): List<SessionActivity> =
        client.connected(device, OrcaChat.readCapabilities) { rpc ->
            val snapshot = OrcaInventory.fetch(rpc, profile, device.server, runtime).snapshot
            if (!snapshot.complete || snapshot.identityConflict) throw ChatTargetLost()
            snapshot.items.filter {
                val ref = it.ref
                ref.kind == SessionKind.CHAT && ref.executionHost?.isLocalServer == true && !it.orphaned &&
                    (only == null || ref.stableId in only)
            }.map { item ->
                val id = item.ref.stableId
                val reply = rpc.call("agentSession.history", buildJsonObject {
                    put("sessionId", id)
                    put("direction", "tail")
                    put("limit", 8)
                }).jsonObject
                if (reply["ok"] != JsonPrimitive(true)) throw ChatTargetLost()
                val journal = ChatJournal(id)
                journal.replace(reply.getValue("page").jsonObject)
                val history = checkNotNull(journal.current)
                val approvals = if (history.prompts.isEmpty()) emptyList() else rpc.currentRequests(id)
                    .filter { it.approval && it.id in history.prompts }.map { it.id }
                val done = if (history.state == AgentState.COMPLETED && !history.working)
                    history.turn?.text("turnId")?.takeIf { it.isNotBlank() } else null
                SessionActivity(item, approvals, done)
            }
        }
}
